package com.teevclean

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DuplicateContentTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun identicalLargeFilesIncludingPartialLastChunkMatch() {
        val first = folder.newFile("first")
        val second = folder.newFile("second")
        val bytes = ByteArray(6 * 1024 * 1024 + 17) { (it % 251).toByte() }
        first.writeBytes(bytes)
        second.writeBytes(bytes)
        assertTrue(equal(first, second, bytes.size.toLong()))
    }

    @Test
    fun sameSampledFingerprintDoesNotAuthorizeDeletion() {
        val size = 12L * 1024 * 1024
        val first = folder.newFile("complete")
        val second = folder.newFile("different")
        for (file in listOf(first, second)) RandomAccessFile(file, "rw").use { it.setLength(size) }
        val samples = FingerprintRanges.of(size)
        val gap = samples.zipWithNext().first { (a, b) -> a.first + a.second < b.first }
        val missedPosition = gap.first.first + gap.first.second
        RandomAccessFile(second, "rw").use { it.seek(missedPosition); it.writeByte(1) }

        assertArrayEquals(sampledDigest(first), sampledDigest(second))
        assertFalse(equal(first, second, size))
    }

    @Test
    fun differentSizesOrIncorrectScannedSizeDoNotMatch() {
        val first = folder.newFile("first").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val second = folder.newFile("second").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        assertFalse(equal(first, second, 3))
        second.writeBytes(first.readBytes())
        assertFalse(equal(first, second, 2))
    }

    @Test
    fun truncationDuringComparisonFailsClosed() {
        val first = folder.newFile("first")
        val second = folder.newFile("second")
        val bytes = ByteArray(200_000)
        first.writeBytes(bytes)
        second.writeBytes(bytes)
        var checks = 0
        assertFalse(equal(first, second, bytes.size.toLong()) {
            if (++checks == 2) RandomAccessFile(second, "rw").use { it.setLength(70_000) }
        })
    }

    @Test
    fun growthDuringComparisonFailsClosed() {
        val first = folder.newFile("first").apply { writeBytes(ByteArray(100_000)) }
        val second = folder.newFile("second").apply { writeBytes(ByteArray(100_000)) }
        var checks = 0
        assertFalse(equal(first, second, first.length()) {
            if (++checks == 2) RandomAccessFile(second, "rw").use { it.setLength(100_001) }
        })
    }

    private fun equal(first: File, second: File, size: Long, checkActive: () -> Unit = {}): Boolean =
        first.inputStream().use { left ->
            second.inputStream().use { right -> DuplicateContent.equal(left.channel, right.channel, size, checkActive) }
        }

    private fun sampledDigest(file: File): ByteArray = RandomAccessFile(file, "r").use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        for ((start, length) in FingerprintRanges.of(file.length())) {
            val bytes = ByteArray(length.toInt())
            input.seek(start)
            input.readFully(bytes)
            digest.update(bytes)
        }
        digest.digest()
    }
}
