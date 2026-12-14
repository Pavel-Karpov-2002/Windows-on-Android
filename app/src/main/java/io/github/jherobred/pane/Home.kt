package io.github.jherobred.pane

import android.os.StatFs
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
fun HomeScreen(onSetup: () -> Unit, onOpen: () -> Unit) {
    val context = LocalContext.current
    val vm by VmService.state.collectAsState()
    var refresh by remember { mutableIntStateOf(0) }
    var settingsOpen by remember { mutableStateOf(false) }
    val created = remember(refresh, vm) { WindowsVm.isCreated(context) }
    val installed = remember(refresh, vm) { WindowsVm.isInstalled(context) }
    val settings = remember(refresh) { WindowsVm.settings(context) }
    val free = remember(refresh, vm) { StatFs(context.filesDir.path).availableBytes / 1e9 }
    val running = vm is VmState.Running || vm is VmState.Starting
    val status = when {
        vm is VmState.Failed -> "Ошибка запуска"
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
        else -> "Добавить Windows"
    }

    Box(Modifier.fillMaxSize().background(Workspace), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 630.dp).fillMaxSize().safeDrawingPadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 25.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text("Windows на Android", Modifier.semantics { heading() }, fontSize = 29.sp,
                lineHeight = 34.sp, letterSpacing = (-0.6).sp, fontWeight = FontWeight.SemiBold)
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Surface)) {
                DesktopBanner()
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(status, fontWeight = FontWeight.Medium, color = when {
                        vm is VmState.Failed -> Pane.Danger
                        installed || running -> Pane.Mint
                        else -> Pane.Accent
                    })
                    if (!created) Text("Скачайте Windows с сайта Microsoft или подключите диск с уже установленной системой.",
                        color = Secondary, fontSize = 15.sp, lineHeight = 21.sp)
                    if (vm is VmState.Failed) {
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
                                    VmService.start(context)
                                    onOpen()
                                }
                                else -> onSetup()
                            }
                        },
                    ) {
                        Icon(if (created) Glyphs.Play else Glyphs.Download, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(action, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (created && !running && WindowsVm.isDiskFresh(context)) {
                OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = ActionShape,
                    onClick = onSetup) { Text("Заменить установочный ISO") }
            }
            Text("Ресурсы", fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ResourceRow("Память Windows", memoryLabel(settings.ramMb))
                HorizontalDivider(color = Line)
                ResourceRow("Ядра процессора", settings.cpus.toString())
                HorizontalDivider(color = Line)
                ResourceRow("Свободно на устройстве", "%.1f ГБ".format(free))
            }
            OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = ActionShape,
                onClick = { settingsOpen = true }) { Text("Настройки виртуальной машины") }
        }
        SettingsPanel(settingsOpen, running = running, onClose = { settingsOpen = false; refresh++ })
    }
}


@Composable
private fun SettingsPanel(open: Boolean, running: Boolean, onClose: () -> Unit) {
    val ctx = LocalContext.current
    if (!open) return
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.safeDrawingPadding().padding(16.dp).widthIn(max = 440.dp).fillMaxWidth()
                .clip(RoundedCornerShape(22.dp)).background(Surface)
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            var s by remember { mutableStateOf(WindowsVm.settings(ctx)) }
            var confirmDelete by remember { mutableStateOf(false) }
            val device = remember { WindowsVm.hardware(ctx) }
            Text("Настройки Windows 11", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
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
            Button(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = ActionShape, onClick = {
                if (!running) WindowsVm.save(ctx, s)
                onClose()
            }) { Text("Готово") }
            if (WindowsVm.isCreated(ctx) && !running) {
                TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    if (confirmDelete) {
                        WindowsVm.delete(ctx)
                        onClose()
                    } else confirmDelete = true
                }) {
                    Text(if (confirmDelete) "Подтвердить удаление" else "Удалить Windows", color = Pane.Danger)
                }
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
private fun DesktopBanner() {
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
            Text("Windows 11", color = Color.White, fontSize = 29.sp, lineHeight = 35.sp, fontWeight = FontWeight.SemiBold)
            Text("ARM64", color = Color.White, fontSize = 15.sp)
        }
    }
}
