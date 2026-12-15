package io.github.jherobred.pane

import org.junit.Assert.*
import org.junit.Test

class FirmwareShellTest {
    private val header = "\u001b[01;01HUEFI Interactive Shell v2.2\r\nEDK II\r\nMapping table\r\n"
    private val nvme = "  FS0: Alias(s):HD0b:;BLK1:\r\n    PciRoot(0x0)/Pci(0x3,0x0)/NVMe(0x1,00)/HD(1,GPT,0x800)\r\n"
    private val usb = "  FS0: Alias(s):BLK2:\r\n    PciRoot(0x0)/Pci(0x2,0x0)/USB(0x3,0x0)/CDROM(0x0)\r\n"
    private val prompt = "\u001b[11;01HShell> "

    @Test fun handlesFragmentedOutputAndOnlyAttemptsEachPathOnce() {
        val shell = FirmwareShell()
        val output = header + nvme + "Press ESC in 1 seconds to skip startup.nsh\r\n" + prompt
        val commands = output.mapNotNull { shell.receive(it.toString()) }
        assertEquals(listOf("fs0:\\efi\\microsoft\\boot\\bootmgfw.efi\r"), commands)
        val echo = commands.single().toList().joinToString("\u001b[11;12H")
        assertNull(shell.receive(echo + "\nNot Found\r\n"))
        val fallback = shell.receive(prompt)
        assertEquals("fs0:\\efi\\boot\\bootaa64.efi\r", fallback)
        assertNull(shell.receive(fallback + "\nNot Found\r\n" + prompt))
        assertNotNull(shell.failure)
        assertNull(shell.receive(prompt))
    }

    @Test fun ignoresUSBAndSelectsTheMappedNvmeAlias() {
        val shell = FirmwareShell()
        assertEquals("fs2:" + FirmwareShell.WINDOWS + "\r",
            shell.receive(header + usb + nvme.replace("FS0", "FS2") + prompt))
        assertNull(shell.failure)
        assertNull(shell.receive("Windows is loading\r\n"))
    }

    @Test fun rescanFindsADelayedNvmeWithoutLaunchingTheUsbLoader() {
        val shell = FirmwareShell()
        assertEquals("map -r\r", shell.receive(header + usb + prompt))
        assertEquals("fs1:" + FirmwareShell.WINDOWS + "\r",
            shell.receive("map -r\r\nMapping table\r\n" + usb + nvme.replace("FS0", "FS1") + prompt))
    }

    @Test fun neverBootsAtPxeOrFromInstallerMediaOrWhenUserIsTyping() {
        val shell = FirmwareShell()
        assertNull(shell.receive(">>Start PXE over IPv4.\r\n"))
        assertNull(shell.receive(prompt))
        assertNull(shell.receive(header + nvme + prompt + "dir"))
        assertNull(shell.failure)
        val noDisk = FirmwareShell()
        assertEquals("map -r\r", noDisk.receive(header + usb + prompt))
        repeat(2) { assertEquals("map -r\r", noDisk.receive("map -r\r\nMapping table\r\n" + usb + prompt)) }
        assertNull(noDisk.receive("map -r\r\nMapping table\r\n" + usb + prompt))
        assertNotNull(noDisk.failure)
    }
}
