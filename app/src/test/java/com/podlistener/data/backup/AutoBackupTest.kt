package com.podlistener.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class AutoBackupTest {

    @Test
    fun intervalsMapToHours() {
        assertEquals(
            listOf(0L, 6L, 12L, 24L, 72L, 168L),
            AutoBackupInterval.entries.map { it.hours },
        )
        assertTrue(AutoBackupInterval.entries.filter { it != AutoBackupInterval.OFF }.all { it.hours >= 1 })
    }

    @Test
    fun unknownIntervalNameMeansOff() {
        assertEquals(AutoBackupInterval.DAILY, AutoBackupInterval.fromName("DAILY"))
        assertEquals(AutoBackupInterval.OFF, AutoBackupInterval.fromName(null))
        assertEquals(AutoBackupInterval.OFF, AutoBackupInterval.fromName("HOURLY"))
    }

    @Test
    fun destinationKeysRoundTrip() {
        AutoBackupDestination.entries.forEach { assertEquals(it, AutoBackupDestination.fromKey(it.key)) }
        assertNull(AutoBackupDestination.fromKey("ftp"))
    }

    @Test
    fun fileNamesCarryKindTimeAndEncryption() {
        val at = LocalDateTime.of(2026, 3, 7, 4, 5)
        assertEquals("PodListener-auto-db-20260307-0405.zip", AutoBackupFiles.name(BackupKind.DATABASE, false, at))
        assertEquals("PodListener-auto-settings-20260307-0405.plbackup", AutoBackupFiles.name(BackupKind.SETTINGS, true, at))
    }

    @Test
    fun parseReadsBackItsOwnNamesOnly() {
        val at = LocalDateTime.of(2026, 11, 13, 23, 59)
        BackupKind.entries.forEach { kind ->
            listOf(true, false).forEach { enc ->
                assertEquals(AutoBackupFiles.Parsed(kind, "20261113-2359"), AutoBackupFiles.parse(AutoBackupFiles.name(kind, enc, at)))
            }
        }
        assertNull(AutoBackupFiles.parse("PodListener-db-20261113-2359.zip")) // manual backup
        assertNull(AutoBackupFiles.parse("PodListener-auto-db-20261113-2359.zip.part"))
        assertNull(AutoBackupFiles.parse("PodListener-auto-db-20261113-2359 (1).zip"))
        assertNull(AutoBackupFiles.parse("holiday.jpg"))
    }

    @Test
    fun pruneKeepsTheNewestOfEachKind() {
        val names = listOf(
            "PodListener-auto-db-20261110-0800.zip",
            "PodListener-auto-db-20261112-0800.plbackup",
            "PodListener-auto-db-20261111-0800.zip",
            "PodListener-auto-settings-20261110-0800.plbackup",
            "PodListener-auto-settings-20261111-0800.plbackup",
            "PodListener-auto-settings-20261112-0800.plbackup",
        )
        assertEquals(
            setOf("PodListener-auto-db-20261110-0800.zip", "PodListener-auto-settings-20261110-0800.plbackup"),
            AutoBackupFiles.toPrune(names, keep = 2).toSet(),
        )
        assertTrue(AutoBackupFiles.toPrune(names, keep = 3).isEmpty())
    }

    @Test
    fun pruneNeverTouchesManualBackupsOrOtherFiles() {
        val names = listOf(
            "PodListener-db-20200101-0000.zip",
            "PodListener-settings-20200101-0000.plbackup",
            "notes.txt",
            "PodListener-auto-db-20261110-0800.zip",
            "PodListener-auto-db-20261111-0800.zip",
        )
        assertEquals(listOf("PodListener-auto-db-20261110-0800.zip"), AutoBackupFiles.toPrune(names, keep = 1))
    }

    @Test
    fun pruneAlwaysKeepsAtLeastOneAndIgnoresDuplicates() {
        val newest = "PodListener-auto-db-20261111-0800.zip"
        val names = listOf("PodListener-auto-db-20261110-0800.zip", newest, newest)
        assertEquals(listOf("PodListener-auto-db-20261110-0800.zip"), AutoBackupFiles.toPrune(names, keep = 0))
        assertTrue(AutoBackupFiles.toPrune(emptyList(), keep = 5).isEmpty())
    }

    @Test
    fun databaseInclusionWorksWithOrWithoutEncryptionPassword() {
        val withDatabase = AutoBackupSettings(includeDatabase = true)
        assertEquals(listOf(BackupKind.SETTINGS, BackupKind.DATABASE), withDatabase.kinds)
        assertNull(withDatabase.copy(password = "12345").effectivePassword)
        assertEquals("123456", withDatabase.copy(password = "123456").effectivePassword)

        val settingsOnly = AutoBackupSettings(includeDatabase = false)
        assertEquals(listOf(BackupKind.SETTINGS), settingsOnly.kinds)
    }
}
