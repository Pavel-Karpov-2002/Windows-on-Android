package io.github.jherobred.pane

import android.os.StatFs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import java.io.File
import kotlinx.coroutines.CancellationException
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.launch
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp


@Composable
internal fun HomeScreen(onSetup: (String, SetupAction) -> Unit, onOpen: () -> Unit) {
    val context = LocalContext.current
    val vm by VmService.state.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    var settingsOpen by remember { mutableStateOf(false) }
    var clearIso by remember { mutableStateOf(false) }
    val running = vm is VmState.Running || vm is VmState.Starting
    val offline = remember { Engine.bundled(context) }
    val usb = remember(refresh, vm) { offline && File(context.filesDir, "vms/$USB_IMAGE").isFile }
    var importing by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }
    var importLabel by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    DisposableEffect(importing, view) {
        val previous = view.keepScreenOn
        if (importing) view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    fun launchDisk(uri: android.net.Uri?) {
        if (importing || running) return
        importing = true
        importError = null
        importLabel = "Подготовка QEMU"
        scope.launch {
            try {
                val app = context.applicationContext
                if (!Engine.isReady(app)) Engine.install(app)
                check(Engine.isReady(app)) { (Engine.state.value as? Engine.State.Failed)?.message ?: "QEMU недоступен" }
                val target = WindowsVm(VmStore.newId())
                val store = WindowsVm.store(app)
                val title = generateSequence(1) { it + 1 }.map {
                    if (it == 1) "Windows 11 Pro RU" else "Windows 11 Pro RU · $it"
                }.first { store.available(target.id, it) }
                importLabel = "Проверка диска"
                if (uri == null) target.importUsb(app, title)
                else target.importDisk(app, uri, title, false) { fraction ->
                    importLabel = if (fraction < 0) "Копирование диска" else "Копирование диска · ${(fraction * 100).toInt()} %"
                }
                VmService.start(context, target)
                onOpen()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                importError = e.localizedMessage ?: "Не удалось подключить диск"
            } finally {
                importing = false
                refresh++
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) launchDisk(uri)
    }
    if (importing) {
        Box(Modifier.fillMaxSize().background(Workspace), contentAlignment = Alignment.Center) {
            Text(importLabel, color = Pane.Accent, fontSize = 18.sp)
        }
        return
    }
    val machines = remember(refresh, vm) { WindowsVm.store(context).ids().map { WindowsVm(it) } }
    val machine = remember(refresh, vm) {
        VmService.active?.takeIf { running } ?: WindowsVm.selected(context)
    }
    val created = machine.isCreated(context)
    val installed = machine.isInstalled(context)
    val settings = remember(machine) { machine.settings(context) }
    val free = remember(refresh, vm) { StatFs(context.filesDir.path).availableBytes / 1e9 }
    val failed = vm is VmState.Failed && VmService.active?.id == machine.id
    val status = when {
        failed -> "Ошибка запуска"
        vm is VmState.Starting -> "Запускается"
        vm is VmState.Running && !installed -> "Идёт установка"
        vm is VmState.Running -> "Работает"
        installed -> "Готова к запуску"
        created -> "Установка начата"
        else -> "Ожидает установки"
    }
    val action = when {
        running -> "Открыть Windows"
        installed -> "Запустить Windows"
        created -> "Продолжить установку"
        else -> "Настроить Windows 11 Pro"
    }

    Box(Modifier.fillMaxSize().background(Workspace), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 630.dp).fillMaxSize().safeDrawingPadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 25.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text("Windows на Android", Modifier.semantics { heading() }, fontSize = 29.sp,
                lineHeight = 34.sp, letterSpacing = (-0.6).sp, fontWeight = FontWeight.SemiBold)
            if (importError != null) Text(importError.orEmpty(), color = Pane.Danger)
            if (offline && !running && created) {
                if (usb) Button(onClick = { launchDisk(null) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Запустить Windows 11 Pro RU")
                } else OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Подключить готовый диск с телефона")
                }
            }
            if (created) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Мои машины · ${machines.size}", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    OutlinedButton(enabled = !running, shape = ActionShape,
                        onClick = { onSetup(VmStore.newId(), SetupAction.CREATE) }) {
                        Text("+ Создать")
                    }
                }
                Column(Modifier.fillMaxWidth().selectableGroup().clip(ActionShape).background(Surface)) {
                    machines.forEachIndexed { index, item ->
                        val selected = item.id == machine.id
                        if (index > 0) HorizontalDivider(color = Line)
                        Row(
                            Modifier.fillMaxWidth().background(if (selected) Selected else Surface)
                                .selectable(selected, enabled = !running, role = Role.RadioButton) {
                                    item.select(context)
                                    refresh++
                                }.heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Column(Modifier.weight(1f)) {
                                Text(item.name(context), fontWeight = FontWeight.Medium)
                                Text(if (selected) status else if (item.isInstalled(context)) "Готова к запуску" else "Установка начата",
                                    color = if (selected) Pane.Accent else Secondary, fontSize = 13.sp)
                            }
                        }
                    }
                }
                if (running) Text("Завершите работу Windows, чтобы выбрать или создать другую машину.", color = Secondary, fontSize = 14.sp)
            }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Surface)) {
                DesktopBanner(if (!created && offline) "Windows 11 Pro RU" else machine.name(context))
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (!created) Text(if (usb) "Готова к запуску" else if (offline) "Автономный запуск" else status,
                        fontWeight = FontWeight.Medium, color = Pane.Accent)
                    if (!created) Text(when {
                        usb -> "Диск уже на телефоне. При первом запуске Windows предложит настроить учётную запись."
                        offline -> "Выберите файл Win11-Pro-RU.qcow2 из комплекта. Диск скопируется один раз. Интернет не нужен."
                        else -> "Укажите имя и пароль. Загрузку Windows и подготовку диска приложение выполнит автоматически."
                    },
                        color = Secondary, fontSize = 15.sp, lineHeight = 21.sp)
                    if (failed) {
                        Text((vm as VmState.Failed).log.lineSequence().take(3).joinToString("\n"),
                            color = Pane.Danger, fontSize = 14.sp)
                    }
                    Button(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        shape = ActionShape,
                        onClick = {
                            when {
                                running -> onOpen()
                                created -> {
                                    VmService.start(context, machine)
                                    onOpen()
                                }
                                usb -> launchDisk(null)
                                offline -> picker.launch(arrayOf("*/*"))
                                else -> onSetup(machine.id, SetupAction.CREATE)
                            }
                        },
                    ) {
                        Icon(if (created || offline) Glyphs.Play else Glyphs.Download, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(when {
                            !created && usb -> "Запустить Windows 11 Pro RU"
                            !created && offline -> "Выбрать диск и запустить"
                            else -> action
                        }, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (!created && offline) TextButton(onClick = { onSetup(machine.id, SetupAction.CREATE) }) {
                Text("Другие способы установки")
            }
            if (created && !running && machine.isDiskFresh(context)) {
                OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = ActionShape,
                    onClick = { onSetup(machine.id, SetupAction.REPLACE_ISO) }) { Text("Заменить установочный ISO") }
            }
            if (created && !running && !machine.isDiskFresh(context)) {
                OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = ActionShape,
                    onClick = { onSetup(machine.id, SetupAction.RECOVERY) }) { Text("Восстановление с ISO") }
            }
            Text("Ресурсы", fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ResourceRow("Память Windows", memoryLabel(settings.ramMb))
                HorizontalDivider(color = Line)
                ResourceRow("Ядра процессора", settings.cpus.toString())
                HorizontalDivider(color = Line)
                if (created) {
                    val bytes = remember(machine) { java.io.File(machine.dir(context), "disk.qcow2").length() }
                    ResourceRow("Размер файла диска", "%.1f ГБ".format(bytes / 1e9))
                    HorizontalDivider(color = Line)
                }
                ResourceRow("Свободно на устройстве", "%.1f ГБ".format(free))
            }
            OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = ActionShape,
                onClick = { settingsOpen = true }) { Text("Настройки виртуальной машины") }
            if (!running && ImageDownloads.cachedPro(context) != null) {
                TextButton(onClick = { clearIso = true }) { Text("Удалить ISO быстрого старта · 7,3 ГБ") }
            }
        }
        if (clearIso && !running) AlertDialog(
            onDismissRequest = { clearIso = false },
            title = { Text("Удалить загруженный ISO?") },
            text = { Text("Диски машин сохранятся. Для нового быстрого старта понадобится повторная загрузка 7,3 ГБ.") },
            dismissButton = { TextButton(onClick = { clearIso = false }) { Text("Отмена") } },
            confirmButton = {
                TextButton(onClick = {
                    ImageDownloads.clear(context, ImageDownloads.Kind.PRO)
                    clearIso = false
                    refresh++
                }) { Text("Удалить", color = Pane.Danger) }
            },
        )
        SettingsPanel(machine, settingsOpen, running = running,
            onRecreate = {
                settingsOpen = false
                onSetup(machine.id, SetupAction.RECREATE)
            },
            onClose = { settingsOpen = false; refresh++ })
    }
}


@Composable
private fun SettingsPanel(machine: WindowsVm, open: Boolean, running: Boolean, onRecreate: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    if (!open) return
    val scope = rememberCoroutineScope()
    var deleting by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    Dialog(onDismissRequest = { if (!deleting) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.safeDrawingPadding().padding(16.dp).widthIn(max = 440.dp).fillMaxWidth()
                .clip(RoundedCornerShape(22.dp)).background(Surface)
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            var s by remember { mutableStateOf(machine.settings(ctx)) }
            var confirmDelete by remember { mutableStateOf(false) }
            val device = remember { machine.hardware(ctx) }
            Text(machine.name(ctx), fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text(if (running) "Для изменения настроек завершите работу Windows." else "Настройки применятся при следующем запуске.",
                color = Secondary, fontSize = 14.sp)
            Stepper("Память Windows", memoryLabel(s.ramMb),
                canDecrease = !running && s.ramMb > 2048,
                canIncrease = !running && s.ramMb < device.maxRam,
                onMinus = { s = s.copy(ramMb = s.ramMb - 512) },
                onPlus = { s = s.copy(ramMb = s.ramMb + 512) })
            val highMemory = s.ramMb > device.recommendedRam
            Text(
                if (highMemory) "Android может остановить Windows при нехватке памяти. Рекомендуется до ${memoryLabel(device.recommendedRam)}."
                else "Рекомендуется до ${memoryLabel(device.recommendedRam)}. Остальная память нужна Android и QEMU.",
                color = if (highMemory) Pane.Amber else Secondary, fontSize = 14.sp,
            )
            Stepper("Ядра процессора", s.cpus.toString(),
                canDecrease = !running && s.cpus > 1,
                canIncrease = !running && s.cpus < device.cores,
                onMinus = { s = s.copy(cpus = s.cpus - 1) },
                onPlus = { s = s.copy(cpus = s.cpus + 1) })
            Button(enabled = !deleting, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = ActionShape, onClick = {
                if (!running) machine.save(ctx, s)
                onClose()
            }) { Text("Готово") }
            if (machine.isCreated(ctx) && !running) {
                HorizontalDivider(color = Line)
                OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = ActionShape,
                    enabled = !deleting, onClick = {
                        machine.save(ctx, s)
                        onRecreate()
                    }) { Text("Пересоздать машину") }
                TextButton(modifier = Modifier.fillMaxWidth(), enabled = !deleting, onClick = { confirmDelete = true }) {
                    Text(if (deleting) "Удаление…" else "Удалить машину", color = Pane.Danger)
                }
                failure?.let { Text(it, color = Pane.Danger) }
                if (confirmDelete) AlertDialog(
                    onDismissRequest = { confirmDelete = false },
                    title = { Text("Удалить «${machine.name(ctx)}»?") },
                    text = { Text("Диск и все файлы этой машины будут удалены без возможности восстановления.") },
                    dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmDelete = false
                            deleting = true
                            scope.launch {
                                try {
                                    machine.delete(ctx)
                                    onClose()
                                } catch (e: Exception) {
                                    failure = e.localizedMessage ?: "Не удалось удалить машину."
                                    deleting = false
                                }
                            }
                        }) { Text("Удалить", color = Pane.Danger) }
                    },
                )
            }
        }
    }
}

private fun memoryLabel(mb: Int): String =
    if (mb % 1024 == 0) "${mb / 1024} ГиБ" else "${mb / 1024},5 ГиБ"

@Composable
private fun Stepper(label: String, value: String, canDecrease: Boolean, canIncrease: Boolean, onMinus: () -> Unit, onPlus: () -> Unit) {
    Column {
        Text(label, color = Secondary)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onMinus, enabled = canDecrease, shape = ActionShape, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(48.dp).semantics { contentDescription = "Уменьшить значение поля «$label»" }) {
                Text("−", fontSize = 22.sp)
            }
            Text(value, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            OutlinedButton(onClick = onPlus, enabled = canIncrease, shape = ActionShape, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(48.dp).semantics { contentDescription = "Увеличить значение поля «$label»" }) {
                Text("+", fontSize = 22.sp)
            }
        }
    }
}

@Composable
internal fun ResourceRow(label: String, value: String, valueColor: Color = Pane.Ink) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Secondary, fontSize = 15.sp)
        Text(value, color = valueColor, fontWeight = FontWeight.Medium, fontSize = 15.sp)
    }
}

@Composable
private fun DesktopBanner(name: String) {
    Box(Modifier.fillMaxWidth().heightIn(min = 144.dp).background(Color(0xFF102E64)), contentAlignment = Alignment.CenterStart) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            // Offset curves create the folded edge of a desktop wallpaper.
            repeat(8) { i ->
                val x = w * (0.25f + i * 0.075f)
                val fold = Path().apply {
                    moveTo(x, h)
                    cubicTo(x + w * .32f, h * .90f, x + w * .08f, -h * .16f, x + w * .63f, -h * .15f)
                    lineTo(w * 1.5f, h)
                    close()
                }
                drawPath(fold, Brush.linearGradient(
                    listOf(Color(0xFF82EBFF), Color(0xFF2179F2), Color(0xFF112A88)),
                    Offset(x + w * .19f, h * .47f), Offset(x + w * .34f, h * .65f)))
            }
            drawRect(Brush.horizontalGradient(listOf(Color(0xFF0D2552), Color(0xEE0D2552), Color.Transparent),
                startX = w * .05f, endX = w * .88f))
        }
        Column(Modifier.padding(20.dp)) {
            Text(name, color = Color.White, fontSize = 29.sp, lineHeight = 35.sp, fontWeight = FontWeight.SemiBold)
            Text("ARM64", color = Color.White, fontSize = 15.sp)
        }
    }
}
