// 职责：实现 Android 端的纯内存 SQLiteDatabase 会话引擎，并在 PWV1 序列化/反序列化瞬时使用零字节覆写擦除的私有过渡文件，绝不留明文与 WAL/SHM 残留。
// 设计初心：兼容 Android API 26+ 系统内置 SQLiteDatabase（不依赖仅 API 30+ 才有的 VACUUM INTO），同时保证解锁态全量运行在 :memory:。
// 数据源与口径：过渡文件仅落于 context.noBackupFilesDir/ram_bridge/ 并在毫秒级读取后覆写零字节删除。
// 上下游调用关系：实现 SqlEngine / SqlSession 接口，被 MainActivity / PwGraphViewModel 注入 VaultRepository。

package com.pwgraph.android.platform

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.storage.SqlEngine
import com.pwgraph.android.core.storage.SqlRow
import com.pwgraph.android.core.storage.SqlSession
import java.io.File
import java.io.RandomAccessFile

private class AndroidSqlRow(private val cols: Map<String, Any?>) : SqlRow {
    private fun raw(col: String): Any? {
        if (cols.containsKey(col)) return cols[col]
        for ((k, v) in cols) {
            if (k.equals(col, ignoreCase = true)) return v
        }
        return null
    }

    override fun getLong(col: String): Long = getLongOrNull(col) ?: 0L
    override fun getLongOrNull(col: String): Long? = when (val v = raw(col)) {
        null -> null
        is Number -> v.toLong()
        else -> v.toString().toLongOrNull()
    }

    override fun getInt(col: String): Int = getIntOrNull(col) ?: 0
    override fun getIntOrNull(col: String): Int? = when (val v = raw(col)) {
        null -> null
        is Number -> v.toInt()
        else -> v.toString().toIntOrNull()
    }

    override fun getString(col: String): String = getStringOrNull(col).orEmpty()
    override fun getStringOrNull(col: String): String? = raw(col)?.toString()
    override fun getBlob(col: String): ByteArray? = raw(col) as? ByteArray
    override fun isNull(col: String): Boolean = raw(col) == null
}

private class AndroidSqlSession(
    private val db: SQLiteDatabase,
    private val bridgeDir: File,
) : SqlSession {
    init {
        configureDb(db)
    }

    override fun exec(sql: String) {
        for (stmt in splitStatements(sql)) {
            db.execSQL(stmt)
        }
    }

    override fun execute(sql: String, args: List<Any?>): Int {
        val stmt: SQLiteStatement = db.compileStatement(sql)
        return stmt.use {
            bindStatement(it, args)
            it.executeUpdateDelete()
        }
    }

    override fun insert(sql: String, args: List<Any?>): Long {
        val stmt: SQLiteStatement = db.compileStatement(sql)
        return stmt.use {
            bindStatement(it, args)
            it.executeInsert()
        }
    }

    override fun query(sql: String, args: List<Any?>): List<SqlRow> {
        val strArgs = Array(args.size) { idx ->
            when (val v = args[idx]) {
                null -> ""
                is Boolean -> if (v) "1" else "0"
                else -> v.toString()
            }
        }
        db.rawQuery(sql, strArgs).use { cursor ->
            val colCount = cursor.columnCount
            val colNames = Array(colCount) { cursor.getColumnName(it) }
            val out = ArrayList<SqlRow>()
            while (cursor.moveToNext()) {
                val map = LinkedHashMap<String, Any?>(colCount)
                for (i in 0 until colCount) {
                    val v: Any? = when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                        else -> cursor.getString(i)
                    }
                    map[colNames[i]] = v
                }
                out.add(AndroidSqlRow(map))
            }
            return out
        }
    }

    override fun beginTransaction() {
        db.beginTransaction()
    }

    override fun setTransactionSuccessful() {
        db.setTransactionSuccessful()
    }

    override fun endTransaction() {
        db.endTransaction()
    }

    override fun totalChanges(): Long {
        db.rawQuery("SELECT total_changes()", null).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    override fun serializeBytes(): ByteArray {
        if (!bridgeDir.exists()) bridgeDir.mkdirs()
        val tmpFile = File(bridgeDir, "ser_${VaultCrypto.randomHex(8)}.db")
        try {
            val dst = SQLiteDatabase.openDatabase(
                tmpFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
            )
            try {
                dst.disableWriteAheadLogging()
                // journal_mode 会返回一行结果（新模式），必须走 rawQuery；execSQL 在 Android 上会抛
                // “Queries can be performed using SQLiteDatabase query or rawQuery methods only.”
                dst.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
                dst.execSQL("PRAGMA foreign_keys=OFF")
                dst.execSQL("PRAGMA synchronous=OFF")
                copyAllData(db, dst)
                dst.execSQL("PRAGMA foreign_keys=ON")
            } finally {
                dst.close()
            }
            return VaultCrypto.normalizeSqliteBytes(tmpFile.readBytes())
        } finally {
            shredSqliteArtifacts(tmpFile)
        }
    }

    override fun close() {
        db.close()
    }

    companion object {
        fun configureDb(database: SQLiteDatabase) {
            database.disableWriteAheadLogging()
            database.execSQL("PRAGMA foreign_keys=ON")
            // secure_delete 即使是在“赋值”，SQLite 也会回一行当前值；用 execSQL 必抛，必须 rawQuery。
            database.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }
        }

        fun copyAllData(src: SQLiteDatabase, dst: SQLiteDatabase) {
            val tables = ArrayList<Pair<String, String>>()
            val indexes = ArrayList<String>()
            var hasSequence = false
            src.rawQuery(
                "SELECT type, name, sql FROM sqlite_master WHERE sql IS NOT NULL",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val type = c.getString(0)
                    val name = c.getString(1)
                    val sql = c.getString(2)
                    if (name == "android_metadata") continue
                    if (name == "sqlite_sequence") {
                        hasSequence = true
                        continue
                    }
                    when (type) {
                        "table" -> tables.add(name to sql)
                        "index" -> indexes.add(sql)
                    }
                }
            }

            dst.beginTransaction()
            try {
                for ((_, createSql) in tables) {
                    dst.execSQL(createSql)
                }
                for ((tblName, _) in tables) {
                    copyTableRows(src, dst, tblName)
                }
                if (hasSequence) {
                    copySqliteSequence(src, dst)
                }
                for (idxSql in indexes) {
                    dst.execSQL(idxSql)
                }
                dst.setTransactionSuccessful()
            } finally {
                dst.endTransaction()
            }
        }

        private fun copyTableRows(src: SQLiteDatabase, dst: SQLiteDatabase, tableName: String) {
            val quoted = "\"${tableName.replace("\"", "\"\"")}\""
            src.rawQuery("SELECT * FROM $quoted", null).use { c ->
                val colCount = c.columnCount
                if (colCount <= 0 || !c.moveToFirst()) return
                val placeholders = (1..colCount).joinToString(",") { "?" }
                val cols = (0 until colCount).joinToString(",") {
                    "\"${c.getColumnName(it).replace("\"", "\"\"")}\""
                }
                val insertStmt = dst.compileStatement("INSERT INTO $quoted($cols) VALUES($placeholders)")
                insertStmt.use { stmt ->
                    do {
                        stmt.clearBindings()
                        for (i in 0 until colCount) {
                            val idx = i + 1
                            when (c.getType(i)) {
                                Cursor.FIELD_TYPE_NULL -> stmt.bindNull(idx)
                                Cursor.FIELD_TYPE_INTEGER -> stmt.bindLong(idx, c.getLong(i))
                                Cursor.FIELD_TYPE_FLOAT -> stmt.bindDouble(idx, c.getDouble(i))
                                Cursor.FIELD_TYPE_BLOB -> stmt.bindBlob(idx, c.getBlob(i))
                                else -> stmt.bindString(idx, c.getString(i))
                            }
                        }
                        stmt.executeInsert()
                    } while (c.moveToNext())
                }
            }
        }

        private fun copySqliteSequence(src: SQLiteDatabase, dst: SQLiteDatabase) {
            val dstHasSeq = dst.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sqlite_sequence'",
                null,
            ).use { it.moveToFirst() }
            if (!dstHasSeq) return
            dst.execSQL("DELETE FROM sqlite_sequence")
            src.rawQuery("SELECT name, seq FROM sqlite_sequence", null).use { c ->
                val stmt = dst.compileStatement("INSERT INTO sqlite_sequence(name, seq) VALUES(?, ?)")
                stmt.use {
                    while (c.moveToNext()) {
                        it.clearBindings()
                        it.bindString(1, c.getString(0))
                        it.bindLong(2, c.getLong(1))
                        it.executeInsert()
                    }
                }
            }
        }

        fun shredSqliteArtifacts(baseFile: File) {
            val zeros = ByteArray(65536)
            for (suffix in listOf("", "-journal", "-wal", "-shm")) {
                val target = File(baseFile.absolutePath + suffix)
                if (!target.isFile) continue
                try {
                    val totalLen = target.length()
                    if (totalLen > 0L) {
                        RandomAccessFile(target, "rw").use { raf ->
                            raf.seek(0)
                            var remaining = totalLen
                            while (remaining > 0L) {
                                val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                                raf.write(zeros, 0, chunk)
                                remaining -= chunk
                            }
                            raf.fd.sync()
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    target.delete()
                }
            }
        }

        private fun splitStatements(sql: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var inSingleQuote = false
            var i = 0
            while (i < sql.length) {
                val ch = sql[i]
                if (!inSingleQuote && ch == '-' && i + 1 < sql.length && sql[i + 1] == '-') {
                    while (i < sql.length && sql[i] != '\n') i++
                    continue
                }
                if (ch == '\'') inSingleQuote = !inSingleQuote
                if (ch == ';' && !inSingleQuote) {
                    val s = cur.toString().trim()
                    if (s.isNotEmpty()) out.add(s)
                    cur.setLength(0)
                } else {
                    cur.append(ch)
                }
                i++
            }
            val tail = cur.toString().trim()
            if (tail.isNotEmpty()) out.add(tail)
            return out
        }

        private fun bindStatement(stmt: SQLiteStatement, args: List<Any?>) {
            stmt.clearBindings()
            args.forEachIndexed { index, v ->
                val pIdx = index + 1
                when (v) {
                    null -> stmt.bindNull(pIdx)
                    is Int -> stmt.bindLong(pIdx, v.toLong())
                    is Long -> stmt.bindLong(pIdx, v)
                    is Float -> stmt.bindDouble(pIdx, v.toDouble())
                    is Double -> stmt.bindDouble(pIdx, v)
                    is Boolean -> stmt.bindLong(pIdx, if (v) 1L else 0L)
                    is ByteArray -> stmt.bindBlob(pIdx, v)
                    else -> stmt.bindString(pIdx, v.toString())
                }
            }
        }
    }
}

class AndroidSqliteEngine(context: Context) : SqlEngine {
    private val bridgeDir = File(context.noBackupFilesDir, "ram_bridge")

    init {
        cleanStaleBridgeFiles()
    }

    private fun cleanStaleBridgeFiles() {
        if (!bridgeDir.isDirectory) return
        val files = bridgeDir.listFiles() ?: return
        for (f in files) {
            if (!f.isFile) continue
            if (f.name.endsWith("-journal") || f.name.endsWith("-wal") || f.name.endsWith("-shm")) continue
            AndroidSqlSession.shredSqliteArtifacts(f)
        }
        // 兜底清除孤立的附属文件
        bridgeDir.listFiles()?.forEach { f ->
            if (f.isFile) AndroidSqlSession.shredSqliteArtifacts(f)
        }
    }

    override fun createEmptySession(): SqlSession {
        val memDb = SQLiteDatabase.create(null)
        return AndroidSqlSession(memDb, bridgeDir)
    }

    override fun openFromBytes(sqliteBytes: ByteArray): SqlSession {
        if (!bridgeDir.exists()) bridgeDir.mkdirs()
        val tmpFile = File(bridgeDir, "des_${VaultCrypto.randomHex(8)}.db")
        try {
            tmpFile.writeBytes(VaultCrypto.normalizeSqliteBytes(sqliteBytes))
            val src = SQLiteDatabase.openDatabase(tmpFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            val memDb = SQLiteDatabase.create(null)
            try {
                src.use {
                    AndroidSqlSession.copyAllData(it, memDb)
                }
                return AndroidSqlSession(memDb, bridgeDir)
            } catch (e: Exception) {
                memDb.close()
                throw e
            }
        } finally {
            AndroidSqlSession.shredSqliteArtifacts(tmpFile)
        }
    }

    override fun openLegacyFile(path: String): SqlSession {
        val src = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
        val memDb = SQLiteDatabase.create(null)
        try {
            src.use {
                AndroidSqlSession.copyAllData(it, memDb)
            }
            return AndroidSqlSession(memDb, bridgeDir)
        } catch (e: Exception) {
            memDb.close()
            throw e
        }
    }
}
