package io.github.jherobred.pane

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One Windows 11 ARM64 machine: its files, its QEMU command line and its unattended setup. */
class WindowsVm(val id: String) {
    init { VmStore.validate(id) }

    companion object {
        internal val preparation = Mutex()
        internal fun store(ctx: Context) = VmStore(File(ctx.filesDir, "vms"))

        fun selected(ctx: Context): WindowsVm {
            val ids = store(ctx).ids()
            val saved = ctx.getSharedPreferences("library", Context.MODE_PRIVATE).getString("selected", null)
            return WindowsVm(ids.firstOrNull { it == saved } ?: ids.firstOrNull() ?: VmStore.LEGACY)
        }
    }

    fun select(ctx: Context) {
        ctx.getSharedPreferences("library", Context.MODE_PRIVATE).edit { putString("selected", id) }
    }

    fun name(ctx: Context) = store(ctx).name(id)

    enum class Edition(val label: String, val key: String) {
        // Microsoft's generic install keys. They pick the edition; they don't activate Windows.
        HOME("Home", "YTMG3-N6DKC-DKB77-7M9GH-8HVX7"),
        PRO("Pro", "VK7JG-NPHTM-C97JM-9MPGT-3V66T"),
    }

    data class Settings(val ramMb: Int, val cpus: Int)

    fun dir(ctx: Context) = store(ctx).dir(id)
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(id, Context.MODE_PRIVATE)

    fun isCreated(ctx: Context) = File(dir(ctx), "disk.qcow2").exists()

    private fun isImported(ctx: Context) = File(dir(ctx), "preinstalled").exists()
    // Only the original directory used a preference. Recreating it must reset the flag too.
    private fun legacy(ctx: Context) = id == VmStore.LEGACY && !File(dir(ctx), "name").exists()
    fun isInstalled(ctx: Context) = isImported(ctx) || File(dir(ctx), "installed").exists() ||
        (legacy(ctx) && prefs(ctx).getBoolean("installed", false))
    fun markInstalled(ctx: Context) = File(dir(ctx), "installed").createNewFile()

    fun installer(ctx: Context): File? {
        val directory = dir(ctx)
        val local = File(directory, "installer.iso")
        if (local.isFile) return local
        val marker = File(directory, "installer.path")
        val external = if (marker.isFile) marker.readText() else if (legacy(ctx)) prefs(ctx).getString("iso", null) else null
        return external?.let(::File)?.takeIf(File::isFile)
    }

    data class Hardware(val totalMb: Int, val cores: Int) {
        val maxRam = (totalMb / 512 * 512).coerceAtLeast(2048)
        val recommendedRam = (totalMb * 3 / 4 / 512 * 512).coerceAtLeast(2048)
        val defaultRam = when {
            totalMb >= 10_240 -> 6144
            totalMb >= 7_000 -> 4096
            else -> 3072
        }

        // Old previews could save the exact 75% boundary, e.g. 8334 MiB.
        fun normalize(settings: Settings) = Settings(
            settings.ramMb.coerceIn(2048, maxRam) / 512 * 512,
            settings.cpus.coerceIn(1, cores),
        )
    }

    fun hardware(ctx: Context): Hardware {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val totalMb = ActivityManager.MemoryInfo().also(am::getMemoryInfo).totalMem shr 20
        val configured = Os.sysconf(OsConstants._SC_NPROCESSORS_CONF).toInt()
        return Hardware(totalMb.toInt(), maxOf(configured, Runtime.getRuntime().availableProcessors()))
    }

    fun settings(ctx: Context): Settings {
        val device = hardware(ctx)
        val p = prefs(ctx)
        return device.normalize(Settings(p.getInt("ram", device.defaultRam), p.getInt("cpus", device.cores.coerceAtMost(4))))
    }

    fun save(ctx: Context, s: Settings) {
        val normalized = hardware(ctx).normalize(s)
        prefs(ctx).edit {
            putInt("ram", normalized.ramMb)
            putInt("cpus", normalized.cpus)
        }
    }

    /** True while the disk is still empty, which is when the installer's "Press any key" prompt shows. */
    fun isDiskFresh(ctx: Context) = !isInstalled(ctx) && File(dir(ctx), "disk.qcow2").length() < (200L shl 20)

    /** Fresh UEFI variables, which resets the firmware's boot list. Only safe before Windows is on the disk. */
    fun resetFirmware(ctx: Context) {
        File(Engine.root(ctx), "usr/share/qemu/edk2-arm-vars.fd").copyTo(File(dir(ctx), "vars.fd"), overwrite = true)
    }


    suspend fun createPro(
        ctx: Context, iso: File, title: String, recreate: Boolean, user: String, password: String,
        report: (String, Float) -> Unit,
    ) = prepare(ctx, title, recreate) { stage ->
        val answer = unattend(Edition.PRO, user, password, "en-US", firstBootOnly = true)
        ProSetup.deploy(ctx, stage, iso, settings(ctx), answer, report)
    }

    suspend fun create(
        ctx: Context,
        source: Uri,
        title: String,
        recreate: Boolean,
        imageName: String,
        edition: Edition,
        user: String,
        password: String,
        onProgress: (Float) -> Unit,
    ) = prepare(ctx, title, recreate) { stage ->
        val iso = if (source.scheme == "file") {
            File(requireNotNull(source.path))
        } else {
            File(stage, "installer.iso").also { VmMedia.copy(ctx, source, it, onProgress) }
        }
        VmMedia.iso(iso)
        val setup = File(stage, "setup").apply { mkdirs() }
        File(setup, "autounattend.xml").writeText(unattend(edition, user, password, language(imageName)))
        Engine.run(Engine.proot(ctx, listOf("qemu-img", "create", "-f", "qcow2", File(stage, "disk.qcow2").path, "128G"), listOf(stage.path)))
        prepareSetupDisc(ctx, stage)
        File(stage, "installer.name").writeText(imageName)
        if (source.scheme == "file") {
            if (iso == File(dir(ctx), "installer.iso")) {
                // Keep the private ISO when the old directory is replaced, without a second 7 GB copy.
                val target = File(stage, "installer.iso")
                try {
                    Files.createLink(target.toPath(), iso.toPath())
                } catch (_: java.io.IOException) {
                    VmMedia.copy(ctx, source, target, onProgress)
                }
            } else {
                File(stage, "installer.path").writeText(iso.canonicalPath)
            }
        }
    }

    suspend fun replaceInstaller(ctx: Context, source: Uri, imageName: String, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        preparation.withLock {
            check(!VmService.busy())
            check(isCreated(ctx) && isDiskFresh(ctx)) { "Установка уже началась. Диск сохранён." }
            val directory = dir(ctx)
            val temp = File(directory, "installer.part")
            try {
                VmMedia.copy(ctx, source, temp, onProgress)
                VmMedia.iso(temp)
                currentCoroutineContext().ensureActive()
                Files.move(temp.toPath(), File(directory, "installer.iso").toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                File(directory, "installer.path").delete()
                File(directory, "installer.name").writeText(imageName)
                ImageDownloads.releaseUnused(ctx)
            } finally {
                temp.delete()
            }
        }
    }

    suspend fun importDisk(ctx: Context, source: Uri, title: String, recreate: Boolean, onProgress: (Float) -> Unit) =
        prepare(ctx, title, recreate) { stage ->
            val disk = File(stage, "disk.qcow2")
            VmMedia.copy(ctx, source, disk, onProgress)
            verifyDisk(ctx, stage, disk)
        }

    // The USB installer publishes the file only after checking its hash. Use the same inode
    // during staging so an interruption cannot lose the incoming image or require a second copy.
    suspend fun importUsb(ctx: Context, title: String) {
        val source = File(ctx.filesDir, "vms/$USB_IMAGE")
        prepare(ctx, title, false) { stage ->
            check(!store(ctx).alreadyPublished(source)) { "Диск уже подключён к другой машине." }
            val disk = File(stage, "disk.qcow2")
            Files.createLink(disk.toPath(), source.toPath())
            verifyDisk(ctx, stage, disk)
        }
        source.delete()
    }

    private fun verifyDisk(ctx: Context, stage: File, disk: File) {
        VmMedia.qcow2(disk)
        Engine.run(Engine.proot(ctx, listOf("qemu-img", "info", "-f", "qcow2", disk.path), listOf(stage.path)))
        File(stage, "preinstalled").writeText("qcow2")
    }

    private suspend fun prepare(ctx: Context, title: String, recreate: Boolean, build: suspend (File) -> Unit) =
        withContext(Dispatchers.IO) {
            preparation.withLock {
                check(!VmService.busy()) { "Сначала остановите запущенную машину." }
                check(Engine.isReady(ctx)) { "Сначала установите QEMU." }
                store(ctx).prepare(id, title, recreate) { stage ->
                    File(Engine.root(ctx), "usr/share/qemu/edk2-arm-vars.fd").copyTo(File(stage, "vars.fd"))
                    build(stage)
                }
                select(ctx)
                ImageDownloads.releaseUnused(ctx)
            }
        }

    /**
     * Builds the setup disc: autounattend.xml plus drivers, which Windows installs at first sign-in.
     * Also repairs discs from 0.1.0 and 0.1.1, which put the drivers in `$WinPEDriver$` without
     * netkvmp.exe: Setup tried to install them itself and stopped with 0x80070002.
     */
    fun prepareSetupDisc(ctx: Context, d: File = dir(ctx)) {
        val setup = File(d, "setup")
        Engine.deleteTree(File(setup, "\$WinPEDriver\$"))
        Engine.deleteTree(File(setup, "Drivers"))
        val drivers = File(setup, "Drivers/NetKVM").apply { mkdirs() }
        for (name in ctx.assets.list("drivers/NetKVM").orEmpty()) {
            ctx.assets.open("drivers/NetKVM/$name").use { input -> File(drivers, name).outputStream().use(input::copyTo) }
        }
        val xml = File(setup, "autounattend.xml")
        xml.writeText(xml.readText().replace("\$WinPEDriver\$", "Drivers"))
        File(d, "setup.iso").delete()
        Engine.run(Engine.proot(ctx, listOf("xorriso", "-as", "mkisofs", "-quiet", "-J", "-R", "-V", "PANE_SETUP", "-o", "${d.path}/setup.iso", setup.path), listOf(d.path)))
    }

    suspend fun delete(ctx: Context) = withContext(Dispatchers.IO) {
        preparation.withLock {
            check(!VmService.busy()) { "Сначала остановите запущенную машину." }
            store(ctx).delete(id)
            prefs(ctx).edit { clear() }
            ImageDownloads.releaseUnused(ctx)
        }
    }

    /** Folders QEMU sees at their real paths: the machine's own files and shared storage, for the ISO. */
    fun binds(ctx: Context) = listOf(dir(ctx).path, "/storage")

    // Recovery only attaches the user's ISO. Never mount setup.iso (its answer file wipes disk 0).
    suspend fun recoveryImage(ctx: Context, source: Uri, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            preparation.withLock {
                check(!VmService.busy() && isCreated(ctx)) { "Сначала остановите машину." }
                val file = if (source.scheme == "file") File(requireNotNull(source.path))
                    else File(dir(ctx), "recovery.iso")
                try {
                    if (source.scheme != "file") VmMedia.copy(ctx, source, file, onProgress)
                    VmMedia.iso(file)
                    file
                } catch (e: Exception) {
                    if (source.scheme != "file") file.delete()
                    throw e
                }
            }
        }

    fun qemuArgs(ctx: Context, recovery: File? = null): List<String> {
        val s = settings(ctx)
        val d = dir(ctx).path
        val fresh = recovery == null && isDiskFresh(ctx)
        val installer = recovery ?: if (isInstalled(ctx)) null else installer(ctx)
        val vars = if (recovery == null) "vars.fd" else "recovery.fd"
        if (recovery != null) {
            File(Engine.root(ctx), "usr/share/qemu/edk2-arm-vars.fd").copyTo(File(d, vars), overwrite = true)
        }
        if (fresh) {
            VmMedia.iso(checkNotNull(installer) { "Установочный ISO недоступен. Выберите другой ISO в главном меню." })
        }
        // Translated code cache: bigger is faster, but it comes out of the phone's RAM.
        val tb = if (s.ramMb >= 6144) 512 else 256
        val args = mutableListOf(
            "qemu-system-aarch64", "-name", "Windows 11",
            "-M", "virt,gic-version=3",
            "-accel", "tcg,thread=multi,tb-size=$tb",
            // pauth-impdef swaps the costly standard pointer-auth cipher for a cheap one under emulation.
            "-cpu", "max,pauth-impdef=on",
            "-smp", "${s.cpus}", "-m", "${s.ramMb}M",
            "-drive", "if=pflash,format=raw,readonly=on,file=/usr/share/qemu/edk2-aarch64-code.fd",
            "-drive", "if=pflash,format=raw,file=$d/$vars",
            "-rtc", "base=localtime",
            // ponytail: ramfb is stuck at 1024x768 with stock firmware. virtio-gpu + viogpudo or a patched
            // firmware would give native resolution, at a cost in emulation speed.
            "-device", "ramfb",
            // Five devices on the default four ports put both boot discs behind an extra USB hub.
            "-device", if (fresh) "qemu-xhci,p2=8,p3=8" else "qemu-xhci", "-device", "usb-kbd", "-device", "usb-tablet",
            "-audiodev", "none,id=snd", "-device", "usb-audio,audiodev=snd",
            // Restrict completed machines to NVMe so EDK II falls back to Shell instead of PXE.
            // USB setup and repair media need the firmware's default boot order.
            "-device", "nvme,drive=disk,serial=pane0" + if (recovery == null && isInstalled(ctx)) ",bootindex=1" else "",
            "-drive", "if=none,id=disk,format=qcow2,file=$d/disk.qcow2,cache=writeback,discard=unmap,detect-zeroes=unmap",
            "-nic", if (recovery != null) "none" else "user,model=virtio-net-pci",
            "-vnc", "unix:$d/vnc.sock,audiodev=snd",
            "-qmp", "unix:$d/qmp.sock,server=on,wait=off",
            "-monitor", "none", "-serial", if (fresh) "file:$d/uefi.log" else "unix:$d/uefi.sock,server=on,wait=off",
        )
        installer?.let {
            val isoPath = it.path.replace(",", ",,")
            args += listOf("-device", "usb-storage,drive=install", "-drive", "if=none,id=install,format=raw,media=cdrom,readonly=on,file=$isoPath")
        }
        if (recovery == null && !isInstalled(ctx) && File(d, "setup.iso").exists()) {
            args += listOf("-device", "usb-storage,drive=setup", "-drive", "if=none,id=setup,format=raw,media=cdrom,readonly=on,file=$d/setup.iso")
        }
        return args
    }

    /** Windows display language from Microsoft's ISO names, e.g. Win11_25H2_English_Arm64.iso. Unknown: Setup asks. */
    private fun language(isoName: String): String? {
        val n = isoName.lowercase()
        return listOf(
            "englishinternational" to "en-GB", "en-gb" to "en-GB", "english" to "en-US", "en-us" to "en-US", "spanish" to "es-ES", "french" to "fr-FR",
            "russian" to "ru-RU", "ru-ru" to "ru-RU", "german" to "de-DE", "italian" to "it-IT", "portuguese" to "pt-BR", "japanese" to "ja-JP", "korean" to "ko-KR",
        ).firstOrNull { n.contains(it.first) }?.second
    }

    private fun unattend(edition: Edition, user: String, password: String, lang: String?, firstBootOnly: Boolean = false): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        val tz = android.icu.util.TimeZone.getWindowsID(java.util.TimeZone.getDefault().id) ?: "UTC"
        val c = """processorArchitecture="arm64" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS""""
        // The keyboard is always US: touch typing and the hardware keyboard both send US scancodes.
        val intl = lang?.let {
            """<InputLocale>0409:00000409</InputLocale><SystemLocale>$it</SystemLocale><UILanguage>$it</UILanguage><UserLocale>$it</UserLocale>"""
        }
        val bypass = listOf("BypassTPMCheck", "BypassSecureBootCheck", "BypassRAMCheck", "BypassCPUCheck", "BypassStorageCheck")
            .mapIndexed { i, v ->
                """<RunSynchronousCommand wcm:action="add"><Order>${i + 1}</Order><Path>reg add HKLM\SYSTEM\Setup\LabConfig /v $v /t REG_DWORD /d 1 /f</Path></RunSynchronousCommand>"""
            }.joinToString("")
        val firstLogon = listOf(
            // Drivers from the setup disc. Installed here, not by Setup, so a driver problem can't stop Setup.
            """cmd /c for %d in (D E F G H I J K L M N O P Q R S T U V W Y Z) do @if exist "%d:\Drivers\NetKVM" pnputil /add-driver "%d:\Drivers\*.inf" /subdirs /install""",
            // Pane's Shut down button presses the virtual power button. Make that shut down, not sleep.
            "powercfg /setacvalueindex SCHEME_CURRENT SUB_BUTTONS PBUTTONACTION 3",
            "powercfg /setactive SCHEME_CURRENT",
        ).mapIndexed { i, cmd ->
            """<SynchronousCommand wcm:action="add"><Order>${i + 1}</Order><CommandLine>${esc(cmd)}</CommandLine></SynchronousCommand>"""
        }.joinToString("")
        val pw = """<Password><Value>${esc(password)}</Value><PlainText>true</PlainText></Password>"""
        val xml = """<?xml version="1.0" encoding="utf-8"?>
<unattend xmlns="urn:schemas-microsoft-com:unattend" xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">
<settings pass="windowsPE">
${intl?.let { """<component name="Microsoft-Windows-International-Core-WinPE" $c><SetupUILanguage><UILanguage>$lang</UILanguage></SetupUILanguage>$it</component>""" } ?: ""}
<component name="Microsoft-Windows-Setup" $c>
<RunSynchronous>$bypass</RunSynchronous>
<DiskConfiguration><Disk wcm:action="add"><DiskID>0</DiskID><WillWipeDisk>true</WillWipeDisk><CreatePartitions>
<CreatePartition wcm:action="add"><Order>1</Order><Type>EFI</Type><Size>300</Size></CreatePartition>
<CreatePartition wcm:action="add"><Order>2</Order><Type>MSR</Type><Size>16</Size></CreatePartition>
<CreatePartition wcm:action="add"><Order>3</Order><Type>Primary</Type><Extend>true</Extend></CreatePartition>
</CreatePartitions><ModifyPartitions>
<ModifyPartition wcm:action="add"><Order>1</Order><PartitionID>1</PartitionID><Label>System</Label><Format>FAT32</Format></ModifyPartition>
<ModifyPartition wcm:action="add"><Order>2</Order><PartitionID>3</PartitionID><Label>Windows</Label><Letter>C</Letter><Format>NTFS</Format></ModifyPartition>
</ModifyPartitions></Disk></DiskConfiguration>
<ImageInstall><OSImage><InstallTo><DiskID>0</DiskID><PartitionID>3</PartitionID></InstallTo></OSImage></ImageInstall>
<UserData><AcceptEula>true</AcceptEula><ProductKey><Key>${edition.key}</Key><WillShowUI>OnError</WillShowUI></ProductKey></UserData>
</component>
</settings>
<settings pass="oobeSystem">
${intl?.let { """<component name="Microsoft-Windows-International-Core" $c>$it</component>""" } ?: ""}
<component name="Microsoft-Windows-Shell-Setup" $c>
<OOBE><HideEULAPage>true</HideEULAPage><HideOEMRegistrationScreen>true</HideOEMRegistrationScreen><HideOnlineAccountScreens>true</HideOnlineAccountScreens><HideWirelessSetupInOOBE>true</HideWirelessSetupInOOBE><ProtectYourPC>1</ProtectYourPC></OOBE>
<UserAccounts><LocalAccounts><LocalAccount wcm:action="add"><Name>${esc(user)}</Name><Group>Administrators</Group>$pw</LocalAccount></LocalAccounts></UserAccounts>
<AutoLogon><Enabled>true</Enabled><LogonCount>1</LogonCount><Username>${esc(user)}</Username>$pw</AutoLogon>
<FirstLogonCommands>$firstLogon</FirstLogonCommands>
<TimeZone>${esc(tz)}</TimeZone>
</component>
</settings>
</unattend>
"""
        if (!firstBootOnly) return xml
        // This is copied into Windows/Panther, never pass disk setup instructions to the applied OS.
        return xml.removeRange(xml.indexOf("<settings pass=\"windowsPE\""), xml.indexOf("<settings pass=\"oobeSystem\""))
    }
}
