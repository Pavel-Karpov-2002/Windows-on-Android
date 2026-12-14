package io.github.jherobred.pane

import android.app.DownloadManager
import android.content.Context
import android.os.Environment
import androidx.core.content.edit
import androidx.core.net.toUri
import java.io.File
import java.net.URI
import java.util.UUID

internal enum class WindowsMedia(
    val language: String,
    val fileLanguage: String,
    private val locale: String,
    private val bytes: Long,
) {
    ENGLISH("English (US)", "English", "en-us", 7_299_147_776),
    ENGLISH_UK("English (UK)", "EnglishInternational", "en-gb", 7_306_639_360),
    RUSSIAN("Русский", "Russian", "ru-ru", 7_253_645_312);

    val filename get() = "Win11_25H2_${fileLanguage}_Arm64.iso"

    fun download() = ImageDownloads.Request(
        "https://software-static.download.prss.microsoft.com/dbazure/888969d5-f34g-4e03-ac9d-1f9786c66749/" +
            "26200.6584.250915-1905.25h2_ge_release_svc_refresh_CLIENT_CONSUMER_A64FRE_$locale.iso",
        filename,
        bytes,
    )
}

internal object ImageDownloads {
    enum class Kind(val extension: String) { ISO("iso"), DISK("qcow2") }

    data class Request(val url: String, val filename: String, val expectedBytes: Long = 0)

    sealed interface State {
        data object Empty : State
        data class Active(val name: String, val progress: Float, val description: String) : State
        data class Ready(val file: File, val name: String) : State
        data class Failed(val message: String) : State
    }

    private fun prefs(ctx: Context, kind: Kind) =
        ctx.getSharedPreferences("image_download_${kind.name}", Context.MODE_PRIVATE)

    private fun manager(ctx: Context) = ctx.getSystemService(DownloadManager::class.java)

    fun directLink(raw: String, kind: Kind): Request {
        val uri = runCatching { URI(raw.trim()) }.getOrNull()
        require(uri?.scheme.equals("https", ignoreCase = true) && uri?.host != null && uri.userInfo == null) {
            "Введите прямую ссылку HTTPS."
        }
        val link = requireNotNull(uri)
        val name = link.path.substringAfterLast('/')
        if (kind == Kind.ISO) {
            require(link.host.lowercase() in setOf(
                "software.download.prss.microsoft.com", "software-static.download.prss.microsoft.com",
                "download.microsoft.com",
            ) && name.endsWith(".iso", true) && Regex("arm64|a64fre", RegexOption.IGNORE_CASE).containsMatchIn(name)) {
                "Скопируйте прямую ссылку на ARM64 ISO со страницы Microsoft."
            }
        }
        return Request(link.toASCIIString(), name.ifBlank { "Windows 11 Pro EN.qcow2" })
    }

    fun start(ctx: Context, kind: Kind, request: Request) {
        clear(ctx, kind)
        val relativePath = "${UUID.randomUUID()}/${kind.name.lowercase()}.${kind.extension}"
        val job = DownloadManager.Request(request.url.toUri())
            .setTitle(request.filename)
            .setAllowedOverRoaming(false)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, relativePath)
        val id = manager(ctx).enqueue(job)
        prefs(ctx, kind).edit {
            putLong("id", id)
            putString("path", relativePath)
            putString("name", request.filename)
            putLong("bytes", request.expectedBytes)
        }
    }

    fun state(ctx: Context, kind: Kind): State {
        val saved = prefs(ctx, kind)
        val id = saved.getLong("id", -1)
        if (id == -1L) return State.Empty
        val name = saved.getString("name", null) ?: return State.Failed("Сведения о загрузке потеряны.")
        return manager(ctx).query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            if (!cursor.moveToFirst()) return@use State.Failed("Загрузка удалена. Запустите её снова.")
            fun number(column: String) = cursor.getLong(cursor.getColumnIndexOrThrow(column))
            when (number(DownloadManager.COLUMN_STATUS).toInt()) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val root = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    val path = saved.getString("path", null)
                    val file = if (root != null && path != null) File(root, path) else null
                    val expected = saved.getLong("bytes", 0)
                    if (file != null && file.isFile && file.length() > 0 && (expected == 0L || expected == file.length())) {
                        State.Ready(file, name)
                    } else State.Failed("Файл отсутствует или скачан не полностью.")
                }
                DownloadManager.STATUS_FAILED -> {
                    val reason = number(DownloadManager.COLUMN_REASON).toInt()
                    State.Failed(if (reason == DownloadManager.ERROR_INSUFFICIENT_SPACE) {
                        "Недостаточно места для загрузки."
                    } else "Не удалось скачать файл (код $reason). Проверьте ссылку и подключение.")
                }
                else -> {
                    val total = number(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    val transferred = number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    val status = number(DownloadManager.COLUMN_STATUS).toInt()
                    val description = when (status) {
                        DownloadManager.STATUS_PAUSED -> "Загрузка приостановлена Android"
                        DownloadManager.STATUS_PENDING -> "Загрузка в очереди"
                        else -> "%.1f ГБ загружено".format(transferred / 1e9)
                    }
                    State.Active(name, if (total > 0) (transferred.toDouble() / total).toFloat() else -1f, description)
                }
            }
        } ?: State.Failed("Системный загрузчик Android недоступен.")
    }

    // Multiple machines can share a read-only ISO. Changing the download selection must
    // not remove the file while a VM still needs it, including an older 0.2.x installation.
    fun inUse(ctx: Context, file: File) = WindowsVm.store(ctx).ids().any { id ->
        val vm = WindowsVm(id)
        !vm.isInstalled(ctx) && vm.installer(ctx)?.canonicalFile == file.canonicalFile
    }

    fun releaseUnused(ctx: Context) = runCatching {
        val retained = ctx.getSharedPreferences("retained_isos", Context.MODE_PRIVATE)
        for ((key, path) in retained.all) {
            if (path is String && !inUse(ctx, File(path))) {
                manager(ctx).remove(key.toLong())
                retained.edit { remove(key) }
            }
        }
    }.getOrNull()

    fun clear(ctx: Context, kind: Kind) {
        val saved = prefs(ctx, kind)
        val id = saved.getLong("id", -1)
        if (id != -1L) {
            val current = if (kind == Kind.ISO) state(ctx, kind) as? State.Ready else null
            if (current != null && inUse(ctx, current.file)) {
                ctx.getSharedPreferences("retained_isos", Context.MODE_PRIVATE).edit {
                    putString(id.toString(), current.file.path)
                }
            } else manager(ctx).remove(id)
        }
        saved.edit { clear() }
    }
}
