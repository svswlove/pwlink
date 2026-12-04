// 职责：提供基于 sqlite-jdbc 的纯内存 SQLite 会话实现，供 JVM 单元测试与跨端互通 CLI 桥复用。
// 设计初心：避免强依赖 Android Framework，使核心 VaultRepository 逻辑可在桌面 JVM 直接与 Python 仓储做字节级对拍。
// 数据源与口径：使用 sqlite:memory: + 临时过渡文件完成序列化，退出即刻销毁临时文件。
// 上下游调用关系：实现 SqlEngine / SqlSession 接口，被 VaultCoreUnitTest 与 InteropCliRunner 使用。

package com.pwgraph.android

import com.pwgraph.android.core.storage.SqlEngine
import com.pwgraph.android.core.storage.SqlRow
import com.pwgraph.android.core.storage.SqlSession
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement

private class JdbcSqlRow(private val cols: Map<String, Any?>) : SqlRow {
    private val lowerCols = cols.entries.associate { it.key.lowercase() to it.value }

    private fun raw(col: String): Any? =
        if (cols.containsKey(col)) cols[col] else lowerCols[col.lowercase()]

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
    override fun getBlob(col: String): ByteArray? = when (val v = raw(col)) {
        is ByteArray -> v
        is java.io.InputStream -> v.readBytes()
        else -> null
    }
    override fun isNull(col: String): Boolean = raw(col) == null
}

private class JdbcSqlSession(private val con: Connection) : SqlSession {
    init {
        configureConnection(con)
    }

    override fun exec(sql: String) {
        con.createStatement().use { st ->
            val cur = StringBuilder()
            var inQuote = false
            for (ch in sql) {
                if (ch == '\'') inQuote = !inQuote
                if (ch == ';' && !inQuote) {
                    val stmt = cur.toString().trim()
                    if (stmt.isNotEmpty()) st.execute(stmt)
                    cur.setLength(0)
                } else {
                    cur.append(ch)
                }
            }
            val tail = cur.toString().trim()
            if (tail.isNotEmpty()) st.execute(tail)
        }
    }

    override fun execute(sql: String, args: List<Any?>): Int {
        con.prepareStatement(sql).use { ps ->
            bindArgs(ps, args)
            return ps.executeUpdate()
        }
    }

    override fun insert(sql: String, args: List<Any?>): Long {
        con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).use { ps ->
            bindArgs(ps, args)
            ps.executeUpdate()
            ps.generatedKeys.use { rs ->
                if (rs.next()) return rs.getLong(1)
            }
            con.createStatement().use { st ->
                st.executeQuery("SELECT last_insert_rowid()").use { rs ->
                    return if (rs.next()) rs.getLong(1) else 0L
                }
            }
        }
    }

    override fun query(sql: String, args: List<Any?>): List<SqlRow> {
        con.prepareStatement(sql).use { ps ->
            bindArgs(ps, args)
            ps.executeQuery().use { rs ->
                val meta = rs.metaData
                val colCount = meta.columnCount
                val rows = ArrayList<SqlRow>()
                while (rs.next()) {
                    val map = LinkedHashMap<String, Any?>(colCount)
                    for (i in 1..colCount) {
                        map[meta.getColumnLabel(i)] = rs.getObject(i)
                    }
                    rows.add(JdbcSqlRow(map))
                }
                return rows
            }
        }
    }

    override fun beginTransaction() {
        con.autoCommit = false
    }

    override fun setTransactionSuccessful() {
        con.commit()
    }

    override fun endTransaction() {
        if (!con.autoCommit) {
            try {
                con.rollback()
            } catch (_: Exception) {
            }
            con.autoCommit = true
        }
    }

    override fun totalChanges(): Long {
        con.createStatement().use { st ->
            st.executeQuery("SELECT total_changes()").use { rs ->
                return if (rs.next()) rs.getLong(1) else 0L
            }
        }
    }

    override fun serializeBytes(): ByteArray {
        val tmpFile = Files.createTempFile("pwgraph_ser_", ".db").toFile()
        try {
            val escaped = tmpFile.absolutePath.replace("'", "''")
            con.createStatement().use { st ->
                st.execute("VACUUM INTO '$escaped'")
            }
            return tmpFile.readBytes()
        } finally {
            tmpFile.delete()
        }
    }

    override fun close() {
        con.close()
    }

    private fun bindArgs(ps: java.sql.PreparedStatement, args: List<Any?>) {
        args.forEachIndexed { index, v ->
            val pIdx = index + 1
            when (v) {
                null -> ps.setObject(pIdx, null)
                is Int -> ps.setInt(pIdx, v)
                is Long -> ps.setLong(pIdx, v)
                is Double -> ps.setDouble(pIdx, v)
                is Float -> ps.setFloat(pIdx, v)
                is Boolean -> ps.setInt(pIdx, if (v) 1 else 0)
                is ByteArray -> ps.setBytes(pIdx, v)
                else -> ps.setString(pIdx, v.toString())
            }
        }
    }

    companion object {
        fun configureConnection(con: Connection) {
            con.createStatement().use { st ->
                st.execute("PRAGMA foreign_keys=ON")
                st.execute("PRAGMA secure_delete=ON")
            }
        }
    }
}

class JdbcSqliteEngine : SqlEngine {
    override fun createEmptySession(): SqlSession {
        val con = DriverManager.getConnection("jdbc:sqlite::memory:")
        return JdbcSqlSession(con)
    }

    override fun openFromBytes(sqliteBytes: ByteArray): SqlSession {
        val tmpFile = Files.createTempFile("pwgraph_deser_", ".db").toFile()
        try {
            tmpFile.writeBytes(sqliteBytes)
            return loadFileIntoMemory(tmpFile)
        } finally {
            tmpFile.delete()
        }
    }

    override fun openLegacyFile(path: String): SqlSession {
        return loadFileIntoMemory(File(path))
    }

    private fun loadFileIntoMemory(file: File): SqlSession {
        val memCon = DriverManager.getConnection("jdbc:sqlite::memory:")
        val escaped = file.absolutePath.replace("'", "''")
        memCon.createStatement().use { st ->
            st.execute("RESTORE FROM '$escaped'")
        }
        return JdbcSqlSession(memCon)
    }
}
