package io.github.jherobred.pane

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.RandomAccessFile
import kotlin.concurrent.thread

sealed interface VmState {
    data object Stopped : VmState
    data object Starting : VmState
    data class Running(
        val since: Long,
        val autoEnter: Boolean,
        val pxe: Boolean = false,
        val bootError: String? = null,
        val recovery: Boolean = false,
    ) : VmState
    data class Failed(val log: String) : VmState
}

/** Owns the QEMU process. A foreground service, so Android leaves Windows running behind other apps. */
class VmService : Service() {
    companion object {
        val state = MutableStateFlow<VmState>(VmState.Stopped)
        private const val SHUTDOWN = "shutdown"
        private const val KILL = "kill"

        @Volatile var active: WindowsVm? = null
            private set

        fun busy() = state.value.let { it is VmState.Running || it is VmState.Starting }

        fun start(ctx: Context, machine: WindowsVm, recovery: File? = null) {
            if (!WindowsVm.preparation.tryLock()) return
            try {
                if (busy() || !machine.isCreated(ctx)) return
                active = machine
                machine.select(ctx)
                state.value = VmState.Starting
                ctx.startForegroundService(Intent(ctx, VmService::class.java).putExtra("machine", machine.id)
                    .putExtra("recovery", recovery?.path))
            } catch (e: Exception) {
                state.value = VmState.Failed(e.localizedMessage ?: "Не удалось запустить машину.")
            } finally {
                WindowsVm.preparation.unlock()
            }
        }
        fun shutdown(ctx: Context) = ctx.startService(Intent(ctx, VmService::class.java).setAction(SHUTDOWN))
        fun kill(ctx: Context) = ctx.startService(Intent(ctx, VmService::class.java).setAction(KILL))

        /** One QMP command on a fresh connection. QMP is QEMU's JSON control socket. */
        private fun qmp(ctx: Context, machine: WindowsVm, command: String, args: String = "{}") {
            LocalSocket().use { s ->
                s.connect(LocalSocketAddress(File(machine.dir(ctx), "qmp.sock").path, LocalSocketAddress.Namespace.FILESYSTEM))
                val r = s.inputStream.bufferedReader()
                val w = s.outputStream.bufferedWriter()
                r.readLine() // greeting
                for (cmd in listOf("""{"execute":"qmp_capabilities"}""", """{"execute":"$command","arguments":$args}""")) {
                    w.write(cmd + "\n")
                    w.flush()
                    while (true) {
                        val line = r.readLine() ?: return
                        if ("\"return\"" in line || "\"error\"" in line) break
                    }
                }
            }
        }
    }

    @Volatile private var process: Process? = null
    @Volatile private var killed = false
    @Volatile private var launching = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val machine = active ?: run {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            SHUTDOWN -> thread { runCatching { qmp(this, machine, "system_powerdown") } }
            KILL -> {
                val target = process
                killed = true
                // proot shrugs off SIGTERM. Ask QEMU to quit; SIGKILL proot (and its children) if that fails.
                thread {
                    if (target == null || process !== target) return@thread
                    runCatching { qmp(this, machine, "quit") }
                    Thread.sleep(3000)
                    if (process === target) target.destroyForcibly()
                }
            }
            else -> if (process == null && !launching && intent?.getStringExtra("machine") == machine.id) {
                launching = true
                killed = false
                startForeground(1, notification("Запуск · " + machine.name(this)))
                state.value = VmState.Starting
                val recovery = intent.getStringExtra("recovery")?.let(::File)
                thread(name = "qemu-launch") { launch(machine, recovery); launching = false }
            }
        }
        return START_NOT_STICKY
    }

    private fun launch(machine: WindowsVm, recovery: File?) {
        val dir = machine.dir(this)
        File(dir, "vnc.sock").delete()
        File(dir, "qmp.sock").delete()
        // Until Windows is on the disk: clean firmware settings (0.1.0 saved a boot list that skips the
        // installer disc) and a freshly built setup disc (0.1.0 and 0.1.1 shipped a broken driver folder).
        val fresh = recovery == null && machine.isDiskFresh(this)
        val firmwareLog = File(dir, "uefi.log")
        val console = File(dir, "uefi.sock")
        console.delete()
        val p = try {
            if (fresh) {
                firmwareLog.delete()
                machine.resetFirmware(this)
                machine.prepareSetupDisc(this)
            }
            Engine.proot(this, machine.qemuArgs(this, recovery), machine.binds(this)).start()
        } catch (e: Exception) {
            finish("Ошибка запуска. ${e.message}")
            return
        }
        process = p
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pane:windows").apply { acquire() }

        thread(name = "qemu-output") {
            val tail = ArrayDeque<String>()
            File(dir, "qemu.log").bufferedWriter().use { log ->
                // Force stop closes this stream under us; that just ends the log.
                runCatching {
                    p.inputStream.bufferedReader().forEachLine {
                        log.appendLine(it)
                        log.flush()
                        tail.addLast(it)
                        if (tail.size > 15) tail.removeFirst()
                    }
                }
            }
            val code = p.waitFor()
            finish(
                when {
                    code == 0 || killed -> null
                    // SIGKILL from outside: on Android 12+ that is usually the phantom process killer.
                    code == 137 -> "Android stopped Windows in the background. In Developer options, turn on " +
                        "\"Disable child process restrictions\", then start Windows again.\n\n" + tail.joinToString("\n")
                    else -> "QEMU stopped with code $code.\n\n" + tail.joinToString("\n")
                }
            )
        }

        thread(name = "qemu-ready") {
            val vnc = File(dir, "vnc.sock")
            repeat(600) {
                if (process !== p) return@thread
                if (vnc.exists()) {
                    val session = VmState.Running(System.currentTimeMillis(), autoEnter = fresh, recovery = recovery != null)
                    if (!state.compareAndSet(VmState.Starting, session)) return@thread
                    getSystemService(NotificationManager::class.java).notify(1, notification("Работает · " + machine.name(this)))
                    if (!fresh) {
                        watchFirmware(p, console, session)
                        return@thread
                    }
                    // The installer's "Press any key to boot from CD or DVD" times out in a few seconds.
                    // Slow phones may reach the prompt late. Stop sending keys shortly after the
                    // firmware starts a boot entry, but keep watching for a fallback to PXE.
                    var startedAt: Int? = null
                    var current = session
                    repeat(200) { tick ->
                        if (process !== p || !machine.isDiskFresh(this)) return@thread
                        val bootLog = runCatching {
                            RandomAccessFile(firmwareLog, "r").use { log ->
                                val size = log.length()
                                val tail = ByteArray(minOf(size, 8192L).toInt())
                                log.seek(size - tail.size)
                                log.readFully(tail)
                                String(tail, Charsets.US_ASCII)
                            }
                        }.getOrDefault("")
                        if ("Start PXE over" in bootLog) {
                            state.compareAndSet(current, current.copy(autoEnter = false, pxe = true))
                            return@thread
                        }
                        if (startedAt == null && "BdsDxe: starting Boot" in bootLog) startedAt = tick
                        if (current.autoEnter && tick - (startedAt ?: tick) >= 15) {
                            val watching = current.copy(autoEnter = false)
                            if (!state.compareAndSet(current, watching)) return@thread
                            current = watching
                        }
                        if (current.autoEnter) {
                            runCatching { qmp(this, machine, "send-key", """{"keys":[{"type":"qcode","data":"ret"}]}""") }
                        }
                        Thread.sleep(1500)
                    }
                    return@thread
                }
                Thread.sleep(100)
            }
        }
    }

    /** QEMU owns the private serial socket. It closes the stream when this VM exits. */
    private fun watchFirmware(p: Process, console: File, session: VmState.Running) {
        val shell = FirmwareShell()
        var prompt = ""
        var pressed = false
        repeat(40) {
            if (process !== p) return
            LocalSocket().use { socket ->
                try {
                    socket.connect(LocalSocketAddress(console.path, LocalSocketAddress.Namespace.FILESYSTEM))
                } catch (_: java.io.IOException) {
                    Thread.sleep(100)
                    return@repeat
                }
                try {
                    val bytes = ByteArray(4096)
                    while (process === p) {
                        val count = socket.inputStream.read(bytes)
                        if (count < 0 || process !== p) return
                        val chunk = String(bytes, 0, count, Charsets.US_ASCII)
                        if (session.recovery && !pressed) {
                            prompt = (prompt + chunk).takeLast(8192)
                            if ("Press any key to boot from CD or DVD" in prompt) {
                                pressed = true
                                runCatching { qmp(this, requireNotNull(active), "send-key", """{"keys":[{"type":"qcode","data":"ret"}]}""") }
                            }
                        }
                        val command = shell.receive(chunk)
                        if (command != null) {
                            if (command == "map -r\r") Thread.sleep(2000)
                            if (process !== p) return
                            socket.outputStream.write(command.toByteArray(Charsets.US_ASCII))
                            socket.outputStream.flush()
                        }
                        shell.failure?.let {
                            state.compareAndSet(session, session.copy(bootError = it))
                            return
                        }
                    }
                } catch (_: java.io.IOException) {
                    // A serial disconnect should never stop the VM or its VNC session.
                }
                return
            }
        }
    }

    private fun finish(error: String?) {
        active?.dir(this)?.let { dir ->
            File(dir, "recovery.fd").delete()
            File(dir, "recovery.iso").delete()
        }
        ImageDownloads.releaseUnused(this)
        process = null
        wakeLock?.takeIf { it.isHeld }?.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        state.value = error?.let { VmState.Failed(it) } ?: VmState.Stopped
    }

    override fun onDestroy() {
        process?.destroyForcibly()
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("vm", "Windows", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, VmService::class.java).setAction(SHUTDOWN), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "vm")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Pane")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Shut down", stop).build())
            .build()
    }
}
