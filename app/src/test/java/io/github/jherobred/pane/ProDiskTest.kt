package io.github.jherobred.pane

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class ProDiskTest {
    @get:Rule val temp = TemporaryFolder()

    private fun read(name: String) = File(temp.root, name).readBytes()
    private fun le(data: ByteArray) = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()

    @Test fun matchingGptTablesWithValidHeaderAndEntriesCrc() {
        ProDisk.write(temp.root)
        val head = read("gpt.raw")
        val tail = read("backup.raw")
        assertEquals(0xEE, head[450].toInt() and 255)
        assertEquals(0xaa55.toShort(), le(head).getShort(510))
        val entries = head.copyOfRange(1024, 1024 + 16384)
        assertArrayEquals(entries, tail.copyOfRange(tail.size - 16896, tail.size - 512))
        val primary = head.copyOfRange(512, 512 + 92)
        val secondary = tail.copyOfRange(tail.size - 512, tail.size - 512 + 92)
        for (h in listOf(primary, secondary)) {
            assertEquals("EFI PART", String(h, 0, 8))
            val checksum = le(h).getInt(16)
            le(h).putInt(16, 0)
            assertEquals(checksum, crc(h))
            assertEquals(crc(entries), le(h).getInt(88))
        }
        assertEquals(1L, le(primary).getLong(24))
        assertEquals(ProDisk.SECTORS - 1, le(primary).getLong(32))
        assertEquals(ProDisk.SECTORS - 1, le(secondary).getLong(24))
        assertEquals(1L, le(secondary).getLong(32))
        assertEquals(ProDisk.SECTORS - 33, le(secondary).getLong(72))
        assertArrayEquals(primary.copyOfRange(56, 72), secondary.copyOfRange(56, 72))
    }

    @Test fun partitionsFollowTheExactImageBoundaries() {
        ProDisk.write(temp.root)
        val bytes = le(read("gpt.raw"))
        fun first(n: Int) = bytes.getLong(1024 + n * 128 + 32)
        fun last(n: Int) = bytes.getLong(1024 + n * 128 + 40)
        assertEquals(2048L, first(0))
        assertEquals(300 * 2048L, last(0) - first(0) + 1)
        assertEquals(last(0) + 1, first(1))
        assertEquals(16 * 2048L, last(1) - first(1) + 1)
        assertEquals(last(1) + 1, first(2))
        assertEquals(ProDisk.OS_FIRST, first(2))
        assertEquals(64L shl 30, (last(2) - first(2) + 1) * 512)
        assertEquals(ProDisk.SECTORS, last(2) + 1 + 2048)
    }
}
