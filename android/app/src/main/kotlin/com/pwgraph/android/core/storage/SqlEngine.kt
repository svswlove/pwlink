// 职责：定义轻量级纯内存 SQLite 会话抽象接口，隔离 Android SQLiteDatabase 与 JVM 测试 sqlite-jdbc 实现。
// 设计初心：让 VaultRepository 零 android.* 依赖，可同时在真机与 JVM 自动化互通测试中执行完全相同的 SQL 逻辑。
// 数据源与口径：所有实例均须强制开启 foreign_keys=ON、secure_delete=ON 且禁用 WAL。
// 上下游调用关系：由 AndroidSqliteEngine（生产）与 JdbcSqliteEngine（JVM 测试）实现，由 VaultRepository 调用。

package com.pwgraph.android.core.storage

import java.io.Closeable

interface SqlRow {
    fun getLong(col: String): Long
    fun getLongOrNull(col: String): Long?
    fun getInt(col: String): Int
    fun getIntOrNull(col: String): Int?
    fun getString(col: String): String
    fun getStringOrNull(col: String): String?
    /** BLOB 列（目前只有附件密文）：其它 getter 会把二进制变成对象地址字符串，读附件必须走这里。 */
    fun getBlob(col: String): ByteArray? = null
    fun isNull(col: String): Boolean
}

interface SqlSession : Closeable {
    fun exec(sql: String)
    fun execute(sql: String, args: List<Any?> = emptyList()): Int
    fun insert(sql: String, args: List<Any?> = emptyList()): Long
    fun query(sql: String, args: List<Any?> = emptyList()): List<SqlRow>
    fun queryOne(sql: String, args: List<Any?> = emptyList()): SqlRow? = query(sql, args).firstOrNull()
    fun beginTransaction()
    fun setTransactionSuccessful()
    fun endTransaction()
    fun totalChanges(): Long
    fun serializeBytes(): ByteArray
}

interface SqlEngine {
    fun createEmptySession(): SqlSession
    fun openFromBytes(sqliteBytes: ByteArray): SqlSession
    fun openLegacyFile(path: String): SqlSession
}
