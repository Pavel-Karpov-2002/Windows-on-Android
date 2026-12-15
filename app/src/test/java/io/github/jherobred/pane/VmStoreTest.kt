package io.github.jherobred.pane

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException

class VmStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { VmStore(temp.root) }
    private val first = VmStore.LEGACY
    private val second = VmStore.newId()

    private fun disk(id: String) = File(store.dir(id), "disk.qcow2")
    private fun legacy() {
        store.dir(first).mkdirs()
        disk(first).writeText("old")
    }

    private suspend fun write(id: String, name: String, content: String, replace: Boolean = false) {
        store.prepare(id, name, replace) { File(it, "disk.qcow2").writeText(content) }
    }

    @Test fun usbDiskSurvivesInterruptedImportAndIsPublishedOnlyOnce() = runBlocking {
        legacy()
        val source = File(temp.root, USB_IMAGE).apply { writeText("ru") }
        val interrupted = File(temp.root, "preparing-$second").apply { mkdirs() }
        Files.createLink(File(interrupted, "disk.qcow2").toPath(), source.toPath())
        store.recover()
        assertTrue(source.isFile)
        assertFalse(interrupted.exists())
        assertFalse(store.alreadyPublished(source))
        store.prepare(second, "Windows 11 Pro RU", false) {
            Files.createLink(File(it, "disk.qcow2").toPath(), source.toPath())
        }
        assertTrue(store.alreadyPublished(source))
        store.recover()
        assertFalse(source.exists())
        assertEquals("ru", disk(second).readText())
        assertEquals("old", disk(first).readText())
    }

    @Test fun legacyAndNewDisksSurviveIndependentRecreationAndDeletion() = runBlocking {
        legacy()
        assertEquals("Windows 11", store.name(first))
        assertEquals("Windows 11 · 2", store.suggestedName())
        write(second, "Игры", "test")
        assertEquals(listOf(first, second), store.ids())
        assertFalse(store.available(second, " windows 11 "))
        assertFalse(store.available(first, "ИГРЫ"))
        assertTrue(store.available(second, "Игры"))
        File(store.dir(second), "vars.fd").writeText("vars")
        write(first, "Работа", "new", replace = true)
        assertEquals("new", disk(first).readText())
        assertEquals("test", disk(second).readText())
        assertEquals("vars", File(store.dir(second), "vars.fd").readText())
        store.delete(first)
        assertEquals(listOf(second), VmStore(temp.root).ids())
        assertEquals("test", disk(second).readText())
    }

    @Test fun failedOrCancelledBuildKeepsOriginalAndCanRetry() = runBlocking {
        legacy()
        for (error in listOf(IllegalStateException(), CancellationException())) {
            val result = runCatching {
                store.prepare(first, "Новая", true) { stage ->
                    File(stage, "disk.qcow2").writeText("partial")
                    throw error
                }
            }
            assertSame(error, result.exceptionOrNull())
            assertEquals("old", disk(first).readText())
            assertEquals("Windows 11", store.name(first))
            assertEquals(listOf(first), temp.root.list()!!.toList())
        }
        write(first, "Новая", "success", true)
        assertEquals("success", disk(first).readText())
    }

    @Test fun interruptedSwapRestoresBackupOrKeepsPublishedDisk() {
        legacy()
        val backup = File(temp.root, "backup-$first")
        Files.move(store.dir(first).toPath(), backup.toPath())
        File(temp.root, "preparing-$first").mkdir()
        store.recover()
        assertEquals("old", disk(first).readText())
        Files.move(store.dir(first).toPath(), backup.toPath())
        store.dir(first).mkdir()
        disk(first).writeText("published")
        store.recover()
        assertEquals("published", disk(first).readText())
        assertFalse(backup.exists())
    }

    @Test fun invalidIdsAndUnconfirmedOverwriteAreRejected() = runBlocking {
        legacy()
        for (id in listOf("", "..", "../windows11", "preparing-windows11", "vm-123")) {
            assertThrows(IllegalArgumentException::class.java) { store.delete(id) }
        }
        assertTrue(runCatching { write(first, "Машина", "bad") }.isFailure)
        assertTrue(runCatching { write(second, "Машина", "bad", true) }.isFailure)
        assertTrue(runCatching { write(second, "Windows 11", "bad") }.isFailure)
        assertEquals("old", disk(first).readText())
    }

    @Test fun reusedPrivateIsoSurvivesDiskReplacement() = runBlocking {
        legacy()
        val iso = File(store.dir(first), "installer.iso")
        iso.writeText("iso")
        store.prepare(first, "Дом", true) {
            Files.createLink(File(it, "installer.iso").toPath(), iso.toPath())
            File(it, "disk.qcow2").writeText("reset")
        }
        assertEquals("iso", iso.readText())
        assertEquals("reset", disk(first).readText())
    }
}
