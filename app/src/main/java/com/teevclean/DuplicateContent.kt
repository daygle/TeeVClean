package com.teevclean

import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Full verification for deletion only; the scan can still use a sampled fingerprint. */
internal object DuplicateContent {
    private const val BUFFER_BYTES = 64 * 1024

    /**
     * Compare every byte of two seekable files with constant memory. Reject short reads,
     * mismatched sizes and files that grow or shrink during the comparison. The caller
     * additionally checks file identity and modification metadata before deleting.
     */
    fun equal(first: FileChannel, second: FileChannel, expectedSize: Long, checkActive: () -> Unit): Boolean {
        if (expectedSize < 0 || first.size() != expectedSize || second.size() != expectedSize) return false
        val left = ByteBuffer.allocate(BUFFER_BYTES)
        val right = ByteBuffer.allocate(BUFFER_BYTES)
        var position = 0L
        while (position < expectedSize) {
            checkActive()
            val length = minOf(BUFFER_BYTES.toLong(), expectedSize - position).toInt()
            if (!readChunk(first, left, position, length) || !readChunk(second, right, position, length)) return false
            if (left != right) return false
            position += length
        }
        checkActive()
        return first.size() == expectedSize && second.size() == expectedSize
    }

    private fun readChunk(channel: FileChannel, buffer: ByteBuffer, start: Long, length: Int): Boolean {
        buffer.clear()
        buffer.limit(length)
        var position = start
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, position)
            if (read <= 0) return false
            position += read
        }
        buffer.flip()
        return true
    }
}
