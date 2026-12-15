package io.github.jherobred.pane

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import java.io.File
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val Workspace = Color(0xFF0B1422)
internal val Surface = Color(0xFF152438)
internal val Selected = Color(0xFF1D3C58)
internal val Line = Color(0xFF3A5368)
internal val Secondary = Color(0xFFB8C9DD)

internal val ActionShape = RoundedCornerShape(13.dp)

private enum class SetupMode(val heading: String) {
    READY("Готовый диск"),
    QUICK("Windows 11 Pro"),
    CUSTOM("Установка из ISO"),
}

internal enum class SetupAction { CREATE, RECREATE, REPLACE_ISO, RECOVERY }

@Composable
internal fun SetupScreen(machine: WindowsVm, action: SetupAction, onBack: () -> Unit, onStarted: () -> Unit) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val engine by Engine.state.collectAsState()
    val scope = rememberCoroutineScope()
    val recovery = action == SetupAction.RECOVERY
    val replacing = action == SetupAction.REPLACE_ISO
    val recreate = action == SetupAction.RECREATE
    val store = remember { WindowsVm.store(context) }
    val original = remember { machine.name(context) }
    val first = rememberSaveable { action == SetupAction.CREATE && store.ids().isEmpty() }
    var title by rememberSaveable { mutableStateOf(if (recreate || replacing || recovery) original else store.suggestedName()) }
    val nameValid = remember(title) { store.available(machine.id, title) }
    var confirm by remember { mutableStateOf(false) }
    val previousIso = remember {
        if (recreate || recovery) machine.installer(context) ?: ImageDownloads.cachedPro(context) else null
    }
    var mode by rememberSaveable { mutableStateOf(if (replacing || recovery) SetupMode.CUSTOM else if (first) SetupMode.QUICK else null) }
    var mediaUri by rememberSaveable { mutableStateOf<String?>(null) }
    var mediaName by rememberSaveable { mutableStateOf("") }
    var edition by rememberSaveable { mutableStateOf(WindowsVm.Edition.PRO) }
    var account by rememberSaveable { mutableStateOf("User") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(-1f) }
    var stage by remember { mutableStateOf("") }
    var loadingImage by remember { mutableStateOf<Job?>(null) }
    val cached = remember(busy) { ImageDownloads.cachedPro(context) != null }
    val screen = LocalView.current
    DisposableEffect(busy, screen) {
        val originalFlag = screen.keepScreenOn
        if (busy) screen.keepScreenOn = true
        onDispose { screen.keepScreenOn = originalFlag }
    }
    var error by remember { mutableStateOf<String?>(null) }

    fun goBack() {
        if (busy) return
        error = null
        when {
            mediaUri != null -> mediaUri = null
            mode != null && !replacing && !recovery -> mode = null
            else -> onBack()
        }
    }

    fun submit() {
        if (busy) return
        val quick = mode == SetupMode.QUICK
        val uri = mediaUri?.toUri() ?: Uri.EMPTY
        busy = true
        stage = ""
        progress = -1f
        error = null
        scope.launch {
            try {
                if (!Engine.isReady(appContext)) Engine.install(appContext)
                check(Engine.isReady(appContext)) {
                    (Engine.state.value as? Engine.State.Failed)?.message ?: "Не удалось установить QEMU."
                }
                if (quick) {
                    val report: (String, Float) -> Unit = { label, fraction ->
                        stage = label
                        progress = fraction
                    }
                    val iso = try {
                        loadingImage = coroutineContext[Job]
                        withContext(Dispatchers.IO) { ImageDownloads.englishPro(appContext, report) }
                    } finally {
                        loadingImage = null
                    }
                    machine.createPro(appContext, iso, title, recreate, account.trim(), password, report)
                    password = ""
                    VmService.start(context, machine)
                    onStarted()
                    return@launch
                }
                if (recovery) {
                    val iso = machine.recoveryImage(appContext, uri) { progress = it }
                    VmService.start(context, machine, iso)
                    onStarted()
                    return@launch
                }
                if (replacing) {
                    machine.replaceInstaller(appContext, uri, mediaName) { progress = it }
                } else if (mode == SetupMode.READY) {
                    machine.importDisk(appContext, uri, title, recreate) { progress = it }
                    if (uri.scheme == "file") withContext(Dispatchers.IO) {
                        runCatching { ImageDownloads.clear(appContext, ImageDownloads.Kind.DISK) }
                    }
                } else {
                    machine.create(appContext, uri, title, recreate, mediaName, edition, account.trim(), password) { progress = it }
                }
                VmService.start(context, machine)
                onStarted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.localizedMessage ?: "Подготовка образа завершилась ошибкой."
            } finally {
                busy = false
            }
        }
    }

    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Пересоздать «$original»?") },
        text = { Text("После подготовки нового диска все файлы на старом диске этой машины будут удалены. Другие машины сохранятся.") },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
        confirmButton = {
            TextButton(onClick = { confirm = false; submit() }) { Text("Пересоздать", color = Pane.Danger) }
        },
    )

    BackHandler { goBack() }
    val scroll = rememberScrollState()
    LaunchedEffect(mode, mediaUri) { scroll.scrollTo(0) }
    LaunchedEffect(busy, error) {
        if (busy || error != null) {
            delay(180)
            scroll.animateScrollTo(scroll.maxValue)
        }
    }

    Box(Modifier.fillMaxSize().background(Workspace), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 630.dp).fillMaxSize().safeDrawingPadding()
                .verticalScroll(scroll).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TextButton(onClick = ::goBack, enabled = !busy) {
                Icon(Glyphs.Back, null, Modifier.size(18.dp))
                Text("Назад")
            }
            Text(if (recovery) "Восстановление Windows" else if (replacing) "Замена ISO" else mode?.heading ?: if (recreate) "Пересоздать машину" else "Новая машина", Modifier.semantics { heading() },
                fontSize = 29.sp, lineHeight = 34.sp, letterSpacing = (-0.6).sp, fontWeight = FontWeight.SemiBold)
            if (mode == null || (first && mode == SetupMode.QUICK)) {
                OutlinedTextField(
                    title, { title = it.take(40) }, enabled = !busy, label = { Text("Название машины") },
                    singleLine = true, shape = ActionShape, modifier = Modifier.fillMaxWidth(),
                    isError = !nameValid,
                )
                if (!nameValid) Text("Укажите уникальное имя машины.", color = Pane.Danger)
                if (recreate) {
                    Text("После подтверждения новый диск заменит диск «$original». Настройки памяти и процессора сохранятся.",
                        color = Pane.Amber)
                }
            } else {
                Text(title.trim(), color = Pane.Accent, fontWeight = FontWeight.Medium)
            }
            when {
                mode == null && !nameValid -> Unit
                mode == null -> {
                    if (previousIso != null) {
                        OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = ActionShape,
                            onClick = {
                                mode = SetupMode.CUSTOM
                                mediaUri = Uri.fromFile(previousIso).toString()
                                mediaName = File(machine.dir(context), "installer.name").takeIf { it.isFile }?.readText()
                                    ?: previousIso.name
                            }) { Text("Использовать доступный ISO") }
                    }
                    SectionTitle("Уже установлена")
                    Column(Modifier.clip(RoundedCornerShape(18.dp)).background(Surface)) {
                        SetupChoice(Glyphs.Play, "Windows 11 Pro English", "Подключите свой диск QCOW2 по ссылке или из файла.") {
                            mode = SetupMode.READY
                        }
                    }
                    SectionTitle("Новая установка")
                    Column(Modifier.clip(RoundedCornerShape(18.dp)).background(Surface)) {
                        SetupChoice(Glyphs.Download, "Быстрый старт Pro", "Приложение само загрузит Windows 11 Pro English и подготовит диск.") {
                            edition = WindowsVm.Edition.PRO
                            mode = SetupMode.QUICK
                        }
                        HorizontalDivider(Modifier.padding(start = 52.dp), color = Line)
                        SetupChoice(Glyphs.Disc, "Выбрать выпуск и язык", "Home или Pro. Скачайте Windows 11 ARM64 или выберите свой ISO.") {
                            edition = WindowsVm.Edition.PRO
                            mode = SetupMode.CUSTOM
                        }
                    }
                    DeviceCheck(machine)
                }
                mediaUri == null && mode != SetupMode.QUICK -> {
                    val current = requireNotNull(mode)
                    if (recovery) {
                        Text("Загрузите среду восстановления с ISO Windows 11 ARM64. Автоматическая установка отключена.", color = Secondary)
                        if (previousIso != null) OutlinedButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = ActionShape,
                            onClick = {
                                mediaUri = Uri.fromFile(previousIso).toString()
                                mediaName = File(machine.dir(context), "installer.name").takeIf { it.isFile }?.readText()
                                    ?: previousIso.name
                            },
                        ) { Text("Использовать доступный ISO") }
                    }
                    ImageSourceScreen(current) { uri, name ->
                        mediaUri = uri.toString()
                        mediaName = name
                    }
                }
                else -> {
                    val current = requireNotNull(mode)
                    val fromDisk = current == SetupMode.READY
                    val quick = current == SetupMode.QUICK
                    if (quick) {
                        Column(Modifier.fillMaxWidth().clip(ActionShape).background(Surface).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("English (US) · ARM64", color = Pane.Accent, fontWeight = FontWeight.SemiBold)
                            Text(if (cached) "Образ Microsoft уже на устройстве. После проверки приложение подготовит диск и запустит Windows."
                                else "Приложение скачает образ Microsoft (7,3 ГБ), подготовит диск и запустит Windows. Для первого запуска нужно около 44 ГБ свободного места.",
                                color = Pane.Ink, fontSize = 15.sp, lineHeight = 21.sp)
                        }
                    } else ImageSummary("Выбран файл", mediaName)
                    if (recovery) {
                        Text("В окне Windows выберите «Восстановить компьютер» (Repair my PC), затем «Поиск и устранение неисправностей» и «Восстановление при загрузке». Для сохранения файлов не выбирайте установку.", color = Pane.Amber)
                    } else if (replacing) {
                        Text("Приложение проверит загрузчик ARM64 и скопирует ISO во внутреннюю память. Виртуальный диск и настройки сохранятся.", color = Secondary)
                    } else if (!fromDisk) {
                        if (current == SetupMode.CUSTOM) {
                            SectionTitle("Выпуск Windows 11")
                            Row(Modifier.fillMaxWidth().selectableGroup().clip(ActionShape).background(Surface)) {
                                WindowsVm.Edition.entries.forEach { option ->
                                    val selected = edition == option
                                    Row(
                                        Modifier.weight(1f).background(if (selected) Selected else Surface)
                                            .selectable(selected, enabled = !busy, role = Role.RadioButton) { edition = option }
                                            .heightIn(min = 50.dp).padding(horizontal = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center,
                                    ) {
                                        RadioButton(selected = selected, onClick = null, enabled = !busy)
                                        Text(option.label, Modifier.padding(start = 6.dp))
                                    }
                                }
                            }
                        }
                        OutlinedTextField(
                            account, { value -> account = value.filter { it >= ' ' && it !in "\"/\\[]:;|=,+*?<>@" }.take(20) },
                            shape = ActionShape, label = { Text("Имя пользователя") }, enabled = !busy,
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            password, { password = it }, shape = ActionShape, label = { Text("Пароль (необязательно)") }, enabled = !busy,
                            singleLine = true, visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
                        )
                        Text(if (quick) "На время первой подготовки подключите питание и оставьте приложение открытым. Для активации нужна лицензия Windows."
                            else "Установка может занять несколько часов. Для активации используйте свою лицензию Windows.", color = Secondary)
                    } else {
                        Text(
                            "Образ должен содержать установленную Windows ARM64 и загрузчик UEFI. Приложение создаст рабочую копию диска.",
                            color = Secondary,
                        )
                    }

                    if (!Engine.isReady(context) && !busy && !Engine.bundled(context)) Text("При первом запуске приложение также скачает QEMU.", color = Secondary)
                    error?.let { Text(it, color = Pane.Danger) }
                    if (busy) {
                        val working = engine as? Engine.State.Working
                        Text(working?.step ?: stage.ifEmpty { "Подготовка виртуальной машины" })
                        DownloadProgress(working?.progress ?: progress)
                        loadingImage?.let { job ->
                            TextButton(onClick = {
                                job.cancel()
                                error = "Подготовка приостановлена. Android продолжит загрузку. Для продолжения нажмите «Подготовить и запустить»."
                            }) { Text("Продолжить позже") }
                        }
                    } else {
                        Button(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = ActionShape,
                            enabled = nameValid && (fromDisk || replacing || recovery || account.isNotBlank()),
                            onClick = {
                                if (recreate) confirm = true else submit()
                            },
                        ) { Text(if (recovery) "Загрузиться с ISO" else if (replacing) "Заменить ISO и запустить" else if (recreate) "Пересоздать и запустить" else if (quick) "Подготовить и запустить" else if (fromDisk) "Импортировать и запустить" else "Установить Windows 11 ${edition.label}") }
                    }
                    if (quick && !busy) TextButton(onClick = { error = null; mode = null }) {
                        Text("Другие способы установки")
                    }
                    DeviceCheck(machine)
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(title, Modifier.semantics { heading() }, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun ImageSummary(title: String, name: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Glyphs.Check, null, Modifier.size(22.dp), tint = Pane.Mint)
        Column {
            Text(title, color = Pane.Mint, fontWeight = FontWeight.Medium)
            Text(name, color = Secondary, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}

@Composable
private fun SetupChoice(icon: ImageVector, title: String, detail: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 17.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = Pane.Accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
            Text(detail, color = Secondary, fontSize = 14.sp, lineHeight = 20.sp)
        }
        Icon(Glyphs.Back, null, Modifier.size(18.dp).rotate(180f).align(Alignment.CenterVertically), tint = Secondary)
    }
}

@Composable
private fun ImageSourceScreen(mode: SetupMode, onSelect: (Uri, String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val kind = if (mode == SetupMode.READY) ImageDownloads.Kind.DISK else ImageDownloads.Kind.ISO
    var image by rememberSaveable { mutableStateOf(WindowsMedia.ENGLISH) }
    var directLink by remember { mutableStateOf("") }
    var showLink by rememberSaveable { mutableStateOf(kind == ImageDownloads.Kind.DISK) }
    var error by remember { mutableStateOf<String?>(null) }
    var showMicrosoft by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var download by remember(kind) { mutableStateOf<ImageDownloads.State?>(null) }
    LaunchedEffect(kind, revision) {
        while (true) {
            download = withContext(Dispatchers.IO) {
                try {
                    ImageDownloads.state(ctx, kind)
                } catch (_: Exception) {
                    ImageDownloads.State.Failed("Системный загрузчик Android недоступен.")
                }
            }
            delay(if (download is ImageDownloads.State.Active) 900 else 2_500)
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val name = withContext(Dispatchers.IO) { displayName(ctx, uri) }
                    onSelect(uri, name)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    error = "Не удалось открыть выбранный файл. Выберите локальный образ."
                }
            }
        }
    }

    fun changeDownload(action: () -> Unit) {
        error = null
        val previous = download
        download = null
        try {
            action()
            revision++
        } catch (e: Exception) {
            download = previous
            error = e.localizedMessage ?: "Не удалось запустить загрузку."
        }
    }

    fun openMicrosoftInBrowser() {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, MicrosoftIso.toUri()))
        } catch (_: Exception) {
            error = "Откройте microsoft.com/software-download/windows11arm64 в браузере."
        }
    }

    if (showMicrosoft) {
        MicrosoftIsoPicker(
            onDismiss = { showMicrosoft = false },
            onBrowser = { showMicrosoft = false; showLink = true; openMicrosoftInBrowser() },
            onLink = { url ->
                if (showMicrosoft) {
                    showMicrosoft = false
                    changeDownload { ImageDownloads.start(ctx, kind, ImageDownloads.directLink(url, kind)) }
                }
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (kind == ImageDownloads.Kind.DISK) {
            Text("Подключите уже установленную Windows 11 Pro English для ARM64.", color = Secondary)
        } else {
            SectionTitle("Windows 11 25H2 ARM64")
            if (download is ImageDownloads.State.Empty || download is ImageDownloads.State.Failed) {
                Text("Язык установочного образа", color = Secondary)
                Column(Modifier.fillMaxWidth().selectableGroup().clip(ActionShape).background(Surface)) {
                    WindowsMedia.entries.forEach { option ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 50.dp).background(if (image == option) Selected else Surface)
                                .selectable(image == option, role = Role.RadioButton) { image = option }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RadioButton(selected = image == option, onClick = null)
                            Text(option.language, fontWeight = if (option == image) FontWeight.SemiBold else FontWeight.Normal)
                        }
                    }
                }
            }
        }

        when (val state = download) {
            null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            is ImageDownloads.State.Active -> {
                SectionTitle("Загрузка образа")
                Text(state.name, fontSize = 14.sp)
                Text(state.description, color = Secondary)
                DownloadProgress(state.progress)
                OutlinedButton(onClick = { changeDownload { ImageDownloads.clear(ctx, kind) } }) { Text("Отменить загрузку") }
            }
            is ImageDownloads.State.Ready -> {
                ImageSummary("Загрузка завершена", state.name)
                Button(modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = ActionShape, onClick = { onSelect(Uri.fromFile(state.file), state.name) }) {
                    Text(if (kind == ImageDownloads.Kind.DISK) "Использовать скачанный диск" else "Использовать скачанный ISO")
                }
                val shared = kind == ImageDownloads.Kind.ISO && ImageDownloads.inUse(ctx, state.file)
                if (shared) Text("Этот образ подключён к машине. При выборе другого ISO прежний файл сохранится.", color = Secondary)
                TextButton(onClick = { changeDownload { ImageDownloads.clear(ctx, kind) } }) {
                    Text(if (shared) "Выбрать другой ISO" else "Удалить скачанный файл")
                }
            }
            else -> {
                if (state is ImageDownloads.State.Failed) Text(state.message, color = Pane.Danger)
                if (kind == ImageDownloads.Kind.ISO) {
                    Button(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = ActionShape,
                        onClick = { changeDownload { ImageDownloads.start(ctx, kind, image.download()) } },
                    ) { Text("Скачать ISO • ${image.language}") }
                }
                if (kind == ImageDownloads.Kind.ISO) {
                    HorizontalDivider(color = Line)
                    OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = ActionShape, onClick = { showMicrosoft = true }) {
                        Text("Выбрать ISO на сайте Microsoft")
                    }
                    TextButton(onClick = { showLink = !showLink }) { Text(if (showLink) "Скрыть поле ссылки" else "Вставить ссылку на ISO") }
                }
                if (showLink) {
                    if (kind == ImageDownloads.Kind.ISO) {
                        Text("Откройте страницу Microsoft, выберите ARM64 и скопируйте ссылку с кнопки скачивания ISO.", color = Secondary)
                        TextButton(onClick = ::openMicrosoftInBrowser) { Text("Открыть страницу Microsoft") }
                    } else {
                        Text("Нужна прямая ссылка на полный диск QCOW2 из доверенного источника.", color = Secondary)
                    }
                    OutlinedTextField(
                        directLink, { directLink = it }, shape = ActionShape, label = { Text("Прямая ссылка HTTPS") },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = directLink.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = ActionShape,
                        onClick = { changeDownload { ImageDownloads.start(ctx, kind, ImageDownloads.directLink(directLink, kind)) } },
                    ) { Text(if (kind == ImageDownloads.Kind.DISK) "Скачать готовый диск" else "Скачать ISO по ссылке") }
                }
            }
        }
        error?.let { Text(it, color = Pane.Danger) }
        OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = ActionShape, onClick = { picker.launch(arrayOf("*/*")) }) {
            Text(if (kind == ImageDownloads.Kind.DISK) "Выбрать файл QCOW2" else "Выбрать локальный ISO")
        }
    }
}

private fun displayName(context: Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: "Локальный образ Windows"

@Composable
private fun DownloadProgress(progress: Float) {
    if (progress < 0f) LinearProgressIndicator(Modifier.fillMaxWidth())
    else {
        val fraction = progress.coerceIn(0f, 1f)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.weight(1f))
            Text("${(fraction * 100).toInt()} %", color = Pane.Accent, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun DeviceCheck(machine: WindowsVm) {
    val ctx = LocalContext.current
    val available = remember(ctx) { StatFs(ctx.filesDir.path).availableBytes }
    val totalMemory = remember(ctx) {
        val manager = ctx.getSystemService(ActivityManager::class.java)
        ActivityManager.MemoryInfo().also(manager::getMemoryInfo).totalMem
    }
    val memory = machine.settings(ctx).ramMb
    HorizontalDivider(color = Line)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ResourceRow("Память устройства", "%.1f ГБ".format(totalMemory / 1e9))
        ResourceRow("Выделено Windows", "%.1f ГиБ".format(memory / 1024.0),
            if (memory < 4096) Pane.Amber else Pane.Ink)
        ResourceRow("Свободно на устройстве", "%.1f ГБ".format(available / 1e9),
            if (available < 30_000_000_000L) Pane.Amber else Pane.Ink)
    }
}
