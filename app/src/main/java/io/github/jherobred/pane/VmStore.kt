package io.github.jherobred.pane

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

internal const val USB_IMAGE = "win11-ru.qcow2"

/** A directory is a machine. Display names never become filesystem or socket paths. */
internal class VmStore(private val root: File) {
    companion object {
        const val LEGACY = "windows11"
        private val validId = Regex("windows11|vm-[0-9a-f]{16}")
        fun newId() = "vm-" + UUID.randomUUID().toString().replace("-", "").take(16)
        fun validate(id: String) = require(validId.matches(id))
    }

    fun dir(id: String): File {
        validate(id)
        return File(root, id)
    }

    fun ids() = root.listFiles().orEmpty().filter {
        validId.matches(it.name) && File(it, "disk.qcow2").isFile
    }.map { it.name }.sortedBy { if (it == LEGACY) "" else it }

    fun name(id: String) = File(dir(id), "name").takeIf { it.isFile }?.readText() ?: "Windows 11"

    fun suggestedName(): String {
        val names = ids().map { name(it).lowercase() }.toSet()
        return generateSequence(1) { it + 1 }.map { if (it == 1) "Windows 11" else "Windows 11 · $it" }
            .first { it.lowercase() !in names }
    }

    fun available(id: String, name: String) = name.isNotBlank() && name.length <= 40 &&
        ids().none { it != id && name(it).equals(name.trim(), ignoreCase = true) }

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
    }

    /** Called at process startup, before a VM can be opened. */
    fun recover() {
        for (file in root.listFiles().orEmpty()) {
            val id = file.name.substringAfter('-')
            if (!validId.matches(id)) continue
            when (file.name) {
                "backup-$id" -> {
                    val dest = dir(id)
                    if (!dest.exists()) move(file, dest)
                    else if (File(dest, "disk.qcow2").isFile) Engine.deleteTree(file)
                }
                "preparing-$id", "removed-$id" -> Engine.deleteTree(file)
            }
        }
        // A crash between publishing the machine and unlinking the USB input must not
        // let two machines open the same writable disk.
        val usb = File(root, USB_IMAGE)
        if (alreadyPublished(usb)) usb.delete()
    }

    fun alreadyPublished(file: File) = file.isFile && ids().any {
        Files.isSameFile(file.toPath(), File(dir(it), "disk.qcow2").toPath())
    }

    suspend fun prepare(id: String, title: String, recreate: Boolean, build: suspend (File) -> Unit) {
        val dest = dir(id)
        val stage = File(root, "preparing-$id")
        val backup = File(root, "backup-$id")
        check(available(id, title)) { "Выберите другое имя виртуальной машины." }
        check(!backup.exists() && (if (recreate) File(dest, "disk.qcow2").isFile else !dest.exists())) {
            "Список машин изменился. Вернитесь на главный экран."
        }
        check(stage.mkdirs()) { "Не удалось создать временную папку." }
        try {
            File(stage, "name").writeText(title.trim())
            build(stage)
            check(File(stage, "disk.qcow2").length() > 0) { "Не удалось подготовить диск." }
            currentCoroutineContext().ensureActive()
            // No suspension between these renames. A backup also survives process death.
            if (recreate) move(dest, backup)
            try {
                move(stage, dest)
            } catch (e: Exception) {
                if (recreate && !dest.exists()) move(backup, dest)
                throw e
            }
            if (recreate) runCatching { Engine.deleteTree(backup) }
        } finally {
            Engine.deleteTree(stage)
        }
    }

    fun delete(id: String) {
        val dest = dir(id)
        check(File(dest, "disk.qcow2").isFile && !File(root, "backup-$id").exists())
        val removed = File(root, "removed-$id")
        move(dest, removed)
        runCatching { Engine.deleteTree(removed) }
    }
}
