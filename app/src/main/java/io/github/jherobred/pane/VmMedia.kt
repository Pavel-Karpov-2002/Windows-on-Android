package io.github.jherobred.pane

import android.content.Context
import android.net.Uri
import android.os.StatFs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile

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

    fun iso(file: File) {
        check(file.isFile && file.canRead() && file.length() > 64L * 1024) { "Не удалось прочитать ISO." }
        RandomAccessFile(file, "r").use { input ->
            val signature = ByteArray(5)
            val valid = (16L..31L).any { sector ->
                input.seek(sector * 2048 + 1)
                input.readFully(signature)
                String(signature, Charsets.US_ASCII) in setOf("CD001", "NSR02", "NSR03")
            }
            check(valid) { "Файл не является установочным ISO. Выберите ISO Windows 11 ARM64." }
        }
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
