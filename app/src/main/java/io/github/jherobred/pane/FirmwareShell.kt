package io.github.jherobred.pane

/** Consumes EDK II's serial console. Never guess which FS alias refers to the NVMe disk. */
internal class FirmwareShell {
    companion object {
        const val WINDOWS = "\\efi\\microsoft\\boot\\bootmgfw.efi"
        const val FALLBACK = "\\efi\\boot\\bootaa64.efi"
        private val ansi = Regex("""\x1b\[[0-9;=?]*[A-Za-z]""")
        private val mapping = Regex(
            """(?im)^[ \t]*(FS[0-9]{1,3}):[^\r\n]*\r?\n[ \t]*PciRoot\([^\r\n]*?/NVMe\([^\r\n]*?/HD\(""",
        )
    }

    private var buffer = ""
    private var commands: List<String>? = null
    private var index = 0
    private var rescans = 0
    var failure: String? = null
        private set

    fun receive(chunk: String): String? {
        if (failure != null) return null
        buffer = (buffer + chunk).takeLast(16384)
        if ('>' !in buffer.takeLast(64)) return null
        val text = ansi.replace(buffer, "")
        if (text.lineSequence().last().trim() != "Shell>") return null
        if (commands == null) {
            if (rescans == 0 && "UEFI Interactive Shell" !in text) return null
            if (rescans > 0 && "map -r" !in text) return null
            if ("Mapping table" !in text) return null
            val aliases = mapping.findAll(text.substringAfterLast("Mapping table"))
                .map { it.groupValues[1].lowercase() }.distinct().take(4).toList()
            if (aliases.isEmpty() && rescans < 3) {
                rescans++
                buffer = ""
                return "map -r\r"
            }
            commands = listOf(WINDOWS, FALLBACK).flatMap { path -> aliases.map { "$it:$path" } }
        }
        val paths = commands.orEmpty()
        if (index > 0 && !text.contains(paths[index - 1], ignoreCase = true)) return null
        buffer = ""
        if (index == paths.size) {
            failure = if (paths.isEmpty()) {
                "UEFI не показал файловую систему на диске NVMe. Проверьте раздел EFI на виртуальном диске."
            } else {
                "UEFI вернулся в Shell после попыток запуска Windows. Проверьте файлы загрузчика на разделе EFI."
            }
            return null
        }
        // Only fixed paths and numeric aliases. Wait for a new prompt before any next attempt.
        return paths[index++] + "\r"
    }
}
