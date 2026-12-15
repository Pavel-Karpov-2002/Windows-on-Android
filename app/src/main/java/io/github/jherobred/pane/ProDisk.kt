package io.github.jherobred.pane

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32

/** A protective MBR, matching primary/backup GPTs and MiB-aligned partitions.
 * qemu-img concatenates the pieces, so a second full raw image is never needed. */
internal object ProDisk {
    const val MIB = 1048576L
    const val EFI_MIB = 300L
    const val OS_MIB = 65536L
    const val OS_FIRST = (1 + EFI_MIB + 16) * 2048
    const val SECTORS = OS_FIRST + (OS_MIB + 1) * 2048

    private fun ByteBuffer.guid(id: UUID) {
        putInt((id.mostSignificantBits ushr 32).toInt())
        putShort((id.mostSignificantBits ushr 16).toShort())
        putShort(id.mostSignificantBits.toShort())
        order(ByteOrder.BIG_ENDIAN).putLong(id.leastSignificantBits).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun crc(bytes: ByteArray, length: Int = bytes.size) =
        CRC32().apply { update(bytes, 0, length) }.value.toInt()

    fun write(dir: File) {
        val entries = ByteBuffer.allocate(128 * 128).order(ByteOrder.LITTLE_ENDIAN)
        fun partition(index: Int, type: String, start: Long, end: Long, label: String) {
            entries.position(index * 128)
            entries.guid(UUID.fromString(type))
            entries.guid(UUID.randomUUID())
            entries.putLong(start).putLong(end).putLong(0)
            entries.put(label.toByteArray(Charsets.UTF_16LE))
        }
        val reserved = (1 + EFI_MIB) * 2048
        partition(0, "c12a7328-f81f-11d2-ba4b-00a0c93ec93b", 2048, reserved - 1, "System")
        partition(1, "e3c9e316-0b5c-4db8-817d-f92df00215ae", reserved, OS_FIRST - 1, "Reserved")
        partition(2, "ebd0a0a2-b9e5-4433-87c0-68b6b72699c7", OS_FIRST, OS_FIRST + OS_MIB * 2048 - 1, "Windows")
        val disk = UUID.randomUUID()
        fun header(current: Long, other: Long, table: Long): ByteArray {
            val b = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
            b.put("EFI PART".toByteArray()).putInt(0x10000).putInt(92).putLong(0)
            b.putLong(current).putLong(other).putLong(34).putLong(SECTORS - 34)
            b.guid(disk)
            b.putLong(table).putInt(128).putInt(128).putInt(crc(entries.array()))
            b.putInt(16, crc(b.array(), 92))
            return b.array()
        }
        val start = ByteBuffer.allocate(MIB.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        start.position(446)
        start.put(byteArrayOf(0, 0, 2, 0, 0xee.toByte(), -1, -1, -1))
        start.putInt(1).putInt((SECTORS - 1).toInt())
        start.putShort(510, 0xaa55.toShort())
        start.position(512)
        start.put(header(1, SECTORS - 1, 2)).put(entries.array())
        val end = ByteBuffer.allocate(MIB.toInt())
        end.position(end.capacity() - 33 * 512)
        end.put(entries.array()).put(header(SECTORS - 1, 1, SECTORS - 33))
        File(dir, "gpt.raw").writeBytes(start.array())
        File(dir, "backup.raw").writeBytes(end.array())
    }
}
