package io.github.jherobred.pane

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/** Build only in VmStore's unpublished staging directory. Never pass an existing VM to WinPE. */
internal object ProSetup {
    const val MIN_FREE = 36_000_000_000L

    suspend fun deploy(
        ctx: Context, stage: File, iso: File, settings: WindowsVm.Settings, accountXml: String,
        report: (String, Float) -> Unit,
    ) {
        val scope = currentCoroutineContext()
        val path = stage.path
        val mounts = listOf(path, "/storage")
        var status = ""
        fun step(message: String) {
            scope.ensureActive()
            status = message
            report(message, -1f)
        }
        fun run(vararg args: String) {
            scope.ensureActive()
            val percent = Regex("""(\d{1,3})(?:\.\d+)?%""")
            Engine.run(Engine.proot(ctx, args.toList(), mounts)) { line ->
                percent.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { report(status, it / 100f) }
            }
        }
        fun allocate(name: String, size: Long) {
            RandomAccessFile(File(stage, name), "rw").use { it.setLength(size) }
        }

        check(StatFs(path).availableBytes >= MIN_FREE) {
            "После загрузки нужно минимум 36 ГБ свободного места для подготовки Windows."
        }
        VmMedia.iso(iso)
        step("Подготовка инструментов")
        val tools = File(Engine.root(ctx), "pane-pro-tools-v1")
        if (!tools.exists()) {
            run("apk", "add", "-U", "--no-progress", "7zip", "ntfs-3g-progs", "wimlib", "mtools")
            tools.createNewFile()
        }
        step("Извлечение файлов Microsoft")
        run("7z", "x", "-tUdf", "-y", "-bsp1", "-o$path/media", iso.path,
            "sources/install.wim", "sources/boot.wim", "efi", "boot/boot.sdi")
        val media = File(stage, "media")
        val sources = File(media, "sources")
        check(File(sources, "install.wim").isFile && File(sources, "boot.wim").isFile) {
            "В ISO отсутствуют образы Windows 11 Pro или WinPE."
        }

        step("Создание разделов GPT и NTFS")
        ProDisk.write(stage)
        allocate("efi.raw", ProDisk.EFI_MIB * ProDisk.MIB)
        allocate("msr.raw", 16 * ProDisk.MIB)
        allocate("windows.raw", ProDisk.OS_MIB * ProDisk.MIB)
        run("mformat", "-i", "$path/efi.raw", "-F", "-v", "PANESYS", "::")
        File(stage, "pane.tag").writeText("PANE")
        run("mcopy", "-i", "$path/efi.raw", "$path/pane.tag", "::pane.tag")
        run("mkntfs", "-F", "-Q", "-L", "Windows", "-s", "512", "-p", ProDisk.OS_FIRST.toString(),
            "-H", "255", "-S", "63", "$path/windows.raw")

        step("Распаковка Windows 11 Pro на диск")
        run("wimlib-imagex", "apply", "$sources/install.wim", "Windows 11 Pro", "$path/windows.raw")
        check(File(sources, "install.wim").delete())
        step("Сборка виртуального диска")
        val parts = listOf("gpt.raw", "efi.raw", "msr.raw", "windows.raw", "backup.raw")
        run("qemu-img", "convert", "-p", "-c", "-f", "raw", "-O", "qcow2",
            *parts.map { "$path/$it" }.toTypedArray(), "$path/disk.qcow2")
        VmMedia.qcow2(File(stage, "disk.qcow2"))
        parts.forEach { check(File(stage, it).delete()) }

        step("Подготовка среды первого запуска")
        val payload = File(stage, "Pane").apply { mkdirs() }
        File(payload, "account.xml").writeText(accountXml)
        fun asset(from: String, to: String) {
            val file = File(payload, to)
            file.parentFile?.mkdirs()
            ctx.assets.open(from).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        asset("pro/prepare.cmd", "prepare.cmd")
        asset("pro/winpeshl.ini", "winpeshl.ini")
        for (f in ctx.assets.list("drivers/NetKVM").orEmpty()) asset("drivers/NetKVM/$f", "NetKVM/$f")
        val boot = "$sources/boot.wim"
        run("wimlib-imagex", "export", boot, "1", "$path/pe.wim", "--boot")
        check(File(boot).delete() && File(stage, "pe.wim").renameTo(File(boot)))
        run("wimlib-imagex", "update", boot, "1", "--command=add $payload /Pane")
        run("wimlib-imagex", "update", boot, "1", "--command=add $payload/winpeshl.ini /Windows/System32/winpeshl.ini")
        allocate("winpe.raw", 1024 * ProDisk.MIB)
        run("mformat", "-i", "$path/winpe.raw", "-F", "-v", "PANEPE", "::")
        run("mcopy", "-i", "$path/winpe.raw", "-s", "$media/boot", "$media/efi", sources.path, "::")
        Engine.deleteTree(media)
        Engine.deleteTree(payload)
        step("Настройка загрузчика Windows · поиск диска может занять несколько минут")
        val args = listOf(
            "qemu-system-aarch64", "-M", "virt,gic-version=3", "-cpu", "max,pauth-impdef=on",
            "-accel", "tcg,thread=multi,tb-size=256", "-smp", settings.cpus.coerceIn(2, 4).toString(),
            "-m", settings.ramMb.coerceIn(3072, 4096).toString() + "M",
            "-drive", "if=pflash,format=raw,readonly=on,file=/usr/share/qemu/edk2-aarch64-code.fd",
            "-drive", "if=pflash,format=raw,file=$path/vars.fd",
            "-device", "ramfb", "-device", "qemu-xhci,p2=8,p3=8",
            "-device", "nvme,drive=disk,serial=pane0",
            "-drive", "if=none,id=disk,format=qcow2,file=$path/disk.qcow2",
            "-device", "usb-storage,drive=pe,removable=on",
            "-drive", "if=none,id=pe,format=raw,readonly=on,file=$path/winpe.raw",
            "-display", "none", "-nic", "none", "-monitor", "none", "-serial", "file:$path/pe.log", "-no-reboot",
        )
        val process = Engine.proot(ctx, args, mounts).redirectOutput(File(stage, "prepare.log")).start()
        try {
            val start = System.nanoTime()
            while (!process.waitFor(2, TimeUnit.SECONDS)) {
                scope.ensureActive()
                val elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)
                check(elapsed < 1800) { "WinPE не завершил подготовку загрузчика за 30 минут." }
                report("Подготовка загрузчика Windows · ${elapsed / 60} мин", -1f)
            }
            check(process.exitValue() == 0) { "Не удалось запустить среду подготовки Windows." }
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
        step("Проверка EFI и Windows Boot Manager")
        run("qemu-img", "dd", "-f", "qcow2", "bs=1M", "count=301", "if=$path/disk.qcow2", "of=$path/verify.raw")
        val esp = "$path/verify.raw@@1048576"
        run("mdir", "-i", esp, "::/pane.ok", "::/EFI/Boot/bootaa64.efi", "::/EFI/Microsoft/Boot/BCD")
        for (name in listOf("verify.raw", "winpe.raw", "pane.tag", "pe.log", "prepare.log")) {
            File(stage, name).delete()
        }
        File(stage, "preinstalled").writeText("Windows 11 Pro")
    }
}
