package io.github.jherobred.pane

import android.content.Context
import android.net.Uri
import android.os.StatFs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Stages multi-gigabyte inputs before publishing a bootable machine. */
internal object VmMedia {
    suspend fun copy(ctx: Context, source: Uri, target: File, onProgress: (Float) -> Unit) {
        val expectedBytes = if (source.scheme == "file") {
            File(requireNotNull(source.path)).length()
        } else {
            ctx.contentResolver.openAssetFileDescriptor(source, "r")?.use { it.length } ?: -1
        }
        check(expectedBytes <= StatFs(target.parentFile!!.path).availableBytes) {
            "Недостаточно места для копирования образа."
        }
        val coroutine = currentCoroutineContext()
        checkNotNull(ctx.contentResolver.openInputStream(source)) { "Не удалось открыть выбранный файл." }.use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(1024 * 1024)
                var copied = 0L
                var lastUpdate = 0L
                onProgress(-1f)
                while (true) {
                    coroutine.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    copied += count
                    if (expectedBytes > 0 && copied - lastUpdate >= 16L * buffer.size) {
                        onProgress((copied.toDouble() / expectedBytes).toFloat().coerceIn(0f, 1f))
                        lastUpdate = copied
                    }
                }
                check(copied > 0 && (expectedBytes < 0 || copied == expectedBytes)) {
                    "Получен неполный образ."
                }
                onProgress(1f)
            }
        }
    }

    // A CD001 signature alone also accepts data discs and x64 installation media.
    // Read the ISO's El Torito catalog and inspect only its EFI boot image.
    fun iso(file: File) {
        check(file.isFile && file.canRead() && file.length() > 64L * 1024) {
            "Не удалось прочитать ISO. Выберите установочный образ Windows 11 ARM64."
        }
        RandomAccessFile(file, "r").use { input ->
            val sector = ByteArray(2048)
            val fields = ByteBuffer.wrap(sector).order(ByteOrder.LITTLE_ENDIAN)
            var catalog = 0L
            for (index in 16L..31L) {
                input.seek(index * 2048)
                input.readFully(sector)
                if (String(sector, 1, 5, Charsets.US_ASCII) != "CD001") continue
                if (sector[0].toInt() == 1) {
                    val blocks = fields.getInt(80).toLong() and 0xffffffffL
                    check(blocks * 2048 <= input.length()) { "ISO загружен не полностью. Скачайте его заново." }
                }
                if (sector[0].toInt() == 0 && String(sector, 7, 23, Charsets.US_ASCII) == "EL TORITO SPECIFICATION") {
                    catalog = fields.getInt(71).toLong() and 0xffffffffL
                    break
                }
            }
            check(catalog > 0 && (catalog + 1) * 2048 <= input.length()) {
                "В образе отсутствует каталог загрузки UEFI. Выберите ISO Windows 11 ARM64."
            }
            input.seek(catalog * 2048)
            input.readFully(sector)
            var efi = sector[1] == 0xef.toByte()
            for (offset in 32 until sector.size step 32) {
                when (sector[offset].toInt() and 0xff) {
                    0x90, 0x91 -> efi = sector[offset + 1] == 0xef.toByte()
                    0x88 -> if (efi) {
                        val start = (fields.getInt(offset + 8).toLong() and 0xffffffffL) * 2048
                        val size = (fields.getShort(offset + 6).toInt() and 0xffff) * 512
                        if (start > 0 && size > 0 && start + size <= input.length() && armBootImage(input, start, size)) return
                    }
                }
            }
            error("Не найден загрузчик BOOTAA64.EFI. Нужен загрузочный ISO Windows 11 для ARM64. Образ x64 не подходит.")
        }
    }

    private fun armBootImage(input: RandomAccessFile, start: Long, size: Int): Boolean {
        // Microsoft's EFI image is FAT. Look for its short directory entry and ARM64 PE header.
        val data = ByteArray(64 * 1024)
        val fields = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var loader = false
        var arm64 = false
        input.seek(start)
        for (position in 0 until size step data.size) {
            val count = minOf(data.size, size - position)
            input.readFully(data, 0, count)
            for (offset in 0 until count step 32) {
                if (data[offset] == 0x42.toByte() && String(data, offset, 11, Charsets.US_ASCII) == "BOOTAA64EFI") {
                    loader = true
                }
                if (offset % 512 == 0 && fields.getShort(offset).toInt() == 0x5a4d) {
                    val header = fields.getInt(offset + 60)
                    if (header in 0..506 && fields.getInt(offset + header) == 0x4550 &&
                        fields.getShort(offset + header + 4) == 0xaa64.toShort()) arm64 = true
                }
                if (loader && arm64) return true
            }
        }
        return false
    }

    fun qcow2(file: File) {
        RandomAccessFile(file, "r").use { input ->
            check(input.length() >= 104 && input.readInt() == 0x514649fb) { "Выберите самостоятельный диск QCOW2." }
            val version = input.readInt()
            check(version in 2..3 && input.readLong() == 0L && input.readInt() == 0) {
                "Диск QCOW2 должен быть полным образом без родительского диска."
            }
            if (version == 3) {
                input.seek(72)
                check((input.readLong() and 4L) == 0L) { "Диск QCOW2 использует внешний файл данных." }
            }
        }
    }
}
