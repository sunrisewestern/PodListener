package com.podlistener.data.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

class BackupCryptoTest {

    private fun roundTrip(size: Int) {
        val dir = Files.createTempDirectory("backup-crypto-test").toFile()
        try {
            val plain = File(dir, "p").apply { writeBytes(Random(size).nextBytes(size)) }
            val enc = File(dir, "e")
            val dec = File(dir, "d")
            BackupCrypto.encrypt(plain, enc, "s3cret!".toCharArray())
            assertTrue(BackupCrypto.isEncrypted(enc))
            assertFalse(BackupCrypto.isEncrypted(plain))
            BackupCrypto.decrypt(enc, dec, "s3cret!".toCharArray())
            assertArrayEquals(plain.readBytes(), dec.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun emptyFile() = roundTrip(0)
    @Test fun small() = roundTrip(1234)
    @Test fun exactlyOneChunk() = roundTrip(1 shl 20)
    @Test fun severalChunks() = roundTrip((1 shl 20) * 2 + 17)

    @Test(expected = WrongPasswordException::class)
    fun wrongPasswordFails() {
        val dir = Files.createTempDirectory("backup-crypto-wrong").toFile()
        try {
            val plain = File(dir, "p").apply { writeText("secret settings") }
            val enc = File(dir, "e")
            BackupCrypto.encrypt(plain, enc, "right".toCharArray())
            BackupCrypto.decrypt(enc, File(dir, "d"), "wrong".toCharArray())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test(expected = WrongPasswordException::class)
    fun truncatedFileFails() {
        val dir = Files.createTempDirectory("backup-crypto-trunc").toFile()
        try {
            val plain = File(dir, "p").apply { writeBytes(Random(1).nextBytes((1 shl 20) * 2)) }
            val enc = File(dir, "e")
            BackupCrypto.encrypt(plain, enc, "pw".toCharArray())
            val bytes = enc.readBytes()
            val lastChunkLen = 4 + 12 + (1 shl 20) + 16
            File(dir, "t").writeBytes(bytes.copyOf(bytes.size - lastChunkLen))
            BackupCrypto.decrypt(File(dir, "t"), File(dir, "d2"), "pw".toCharArray())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test(expected = WrongPasswordException::class)
    fun cutMidChunkFails() {
        val dir = Files.createTempDirectory("backup-crypto-cut").toFile()
        try {
            val plain = File(dir, "p").apply { writeBytes(Random(2).nextBytes(5000)) }
            val enc = File(dir, "e")
            BackupCrypto.encrypt(plain, enc, "pw".toCharArray())
            val bytes = enc.readBytes()
            File(dir, "t").writeBytes(bytes.copyOf(bytes.size - 100))
            BackupCrypto.decrypt(File(dir, "t"), File(dir, "d"), "pw".toCharArray())
        } finally {
            dir.deleteRecursively()
        }
    }
}
