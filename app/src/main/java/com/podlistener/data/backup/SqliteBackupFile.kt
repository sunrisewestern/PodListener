package com.podlistener.data.backup

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File

/** Read-only access to a backup SQLite file, tolerant of tables and columns older versions lack. */
internal class SqliteBackupFile private constructor(val db: SQLiteDatabase) : AutoCloseable {
    val tables: Set<String> = db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
        buildSet { while (c.moveToNext()) add(c.getString(0)) }
    }
    val userVersion: Int = db.rawQuery("PRAGMA user_version", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun columns(table: String): Set<String> =
        db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
            val name = c.getColumnIndexOrThrow("name")
            buildSet { while (c.moveToNext()) add(c.getString(name)) }
        }

    /**
     * "alias.name AS name" for each wanted column the table has, "NULL AS name" for the others,
     * so one query works across versions.
     */
    fun select(alias: String, table: String, vararg names: String, prefix: String = ""): String {
        val have = columns(table)
        return names.joinToString { n -> if (n in have) "$alias.`$n` AS `$prefix$n`" else "NULL AS `$prefix$n`" }
    }

    fun <T> query(sql: String, row: (Cursor) -> T): List<T> =
        db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(row(c)) } }

    override fun close() = db.close()

    companion object {
        fun open(file: File, notThisKind: String): SqliteBackupFile {
            val db = try {
                SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            } catch (e: SQLiteException) {
                throw BackupException(notThisKind, e)
            }
            return try {
                SqliteBackupFile(db)
            } catch (e: SQLiteException) { // not SQLite after all, or damaged
                db.close()
                throw BackupException(notThisKind, e)
            }
        }
    }
}

// Missing (NULL) values fall back to defaults.
internal fun Cursor.index(name: String) = getColumnIndex(name).takeIf { it >= 0 && !isNull(it) }
internal fun Cursor.string(name: String): String? = index(name)?.let(::getString)
internal fun Cursor.long(name: String, default: Long = 0): Long = index(name)?.let(::getLong) ?: default
internal fun Cursor.longOrNull(name: String): Long? = index(name)?.let(::getLong)
internal fun Cursor.int(name: String, default: Int): Int = index(name)?.let(::getInt) ?: default
internal fun Cursor.double(name: String): Double? = index(name)?.let(::getDouble)
