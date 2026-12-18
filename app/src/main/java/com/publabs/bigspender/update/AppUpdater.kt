package com.publabs.bigspender.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.publabs.bigspender.BuildConfig
import com.publabs.bigspender.data.repo.SettingsRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** The newest build GitHub has published. */
data class ReleaseInfo(val build: Int, val assetUrl: String, val sizeBytes: Long, val notes: String)

data class UpdateState(
    /** A read-only GitHub token is saved (the repository is private). */
    val hasToken: Boolean = false,
    val checking: Boolean = false,
    /** Set after a successful check; newer than this build when [updateAvailable]. */
    val latest: ReleaseInfo? = null,
    /** 0..100 while the APK downloads. */
    val downloadPercent: Int? = null,
    val message: String? = null,
) {
    val updateAvailable: Boolean get() = latest != null && latest.build > BuildConfig.BUILD_NUMBER
}

/**
 * Finds, downloads and hands to Android's installer the APK that GitHub builds on every push
 * (the "latest" release, see .github/workflows/build.yml). Android does not let a sideloaded app
 * install silently, so the last step is always the system's own confirmation.
 *
 * The repository is private: requests carry a read-only token kept in the household settings
 * (`extras.githubToken`), so one person creates it and both phones can update.
 */
class AppUpdater(
    private val context: Context,
    private val settings: SettingsRepository,
    private val client: OkHttpClient = OkHttpClient(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    init {
        scope.launch { settings.observe().collect { s -> _state.update { it.copy(hasToken = tokenFrom(s.extras) != null) } } }
    }

    suspend fun saveToken(token: String?) {
        val cleaned = token?.trim()?.takeIf { it.isNotEmpty() }
        settings.save { current ->
            val extras = runCatching { Json.parseToJsonElement(current.extras) as JsonObject }.getOrDefault(JsonObject(emptyMap()))
            val updated = if (cleaned == null) extras - EXTRAS_KEY_TOKEN else extras + (EXTRAS_KEY_TOKEN to JsonPrimitive(cleaned))
            current.copy(extras = JsonObject(updated).toString())
        }
        _state.update { it.copy(latest = null, message = if (cleaned == null) "Token removed." else "Token saved.") }
    }

    /** [quiet]: a start-up check, which says nothing unless there is an update. */
    fun check(quiet: Boolean = false) {
        if (_state.value.checking) return
        scope.launch {
            val token = tokenFrom(settings.get().extras)
            if (token == null) {
                if (!quiet) _state.update { it.copy(message = "Save a GitHub token first.") }
                return@launch
            }
            _state.update { it.copy(checking = true, message = null) }
            val result = runCatching { withContext(Dispatchers.IO) { fetchLatest(token) } }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            _state.update { s ->
                val latest = result.getOrNull()
                s.copy(
                    checking = false,
                    latest = latest ?: s.latest,
                    message = when {
                        quiet -> null
                        latest == null -> result.exceptionOrNull()?.message ?: "The check failed."
                        latest.build > BuildConfig.BUILD_NUMBER -> null
                        else -> "This is the newest build (#${latest.build})."
                    },
                )
            }
        }
    }

    /** Downloads the newest APK and opens Android's installer on it. */
    fun downloadAndInstall() {
        val release = _state.value.latest ?: return
        if (_state.value.downloadPercent != null) return
        scope.launch {
            _state.update { it.copy(downloadPercent = 0, message = null) }
            try {
                val token = tokenFrom(settings.get().extras) ?: throw IOException("Save a GitHub token first.")
                val file = withContext(Dispatchers.IO) { download(release, token) }
                _state.update { it.copy(downloadPercent = null) }
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                context.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(downloadPercent = null, message = e.message ?: "The download failed.") }
            }
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    private fun fetchLatest(token: String): ReleaseInfo {
        val request = Request.Builder().url("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/tags/$RELEASE_TAG")
            .header("Authorization", "Bearer $token").header("Accept", "application/vnd.github+json").build()
        client.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) throw IOException(explain(response.code))
            return parseRelease(body) ?: throw IOException("GitHub's latest release has no APK yet.")
        }
    }

    private fun download(release: ReleaseInfo, token: String): File {
        val directory = File(context.cacheDir, UPDATE_DIR).apply { mkdirs() }
        val file = File(directory, "big-spender.apk")
        // GitHub answers with a redirect to its file store; OkHttp drops the token on the way there.
        val request = Request.Builder().url(release.assetUrl)
            .header("Authorization", "Bearer $token").header("Accept", "application/octet-stream").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException(explain(response.code))
            val total = response.body.contentLength().takeIf { it > 0 } ?: release.sizeBytes
            response.body.byteStream().use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var shown = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                        if (percent != shown) {
                            shown = percent
                            _state.update { it.copy(downloadPercent = percent) }
                        }
                    }
                }
            }
        }
        if (release.sizeBytes > 0 && file.length() != release.sizeBytes) throw IOException("The download was cut short. Try again.")
        return file
    }

    companion object {
        const val EXTRAS_KEY_TOKEN = "githubToken"
        const val RELEASE_TAG = "latest"
        /** Under the cache directory; listed in res/xml/file_paths.xml. */
        const val UPDATE_DIR = "updates"

        private val BUILD_IN_NAME = Regex("#(\\d+)")

        fun tokenFrom(extras: String): String? = runCatching {
            (Json.parseToJsonElement(extras) as JsonObject)[EXTRAS_KEY_TOKEN]?.jsonPrimitive?.contentOrNull?.trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }

        /** From GitHub's release JSON; the build number is the "#N" in the release title. Null when unusable. */
        fun parseRelease(json: String): ReleaseInfo? = runCatching {
            val release = Json.parseToJsonElement(json).jsonObject
            val build = BUILD_IN_NAME.find(release["name"]?.jsonPrimitive?.contentOrNull.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            val asset = release["assets"]?.jsonArray?.map { it.jsonObject }
                ?.firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull?.endsWith(".apk") == true }
            val url = asset?.get("url")?.jsonPrimitive?.contentOrNull
            if (build == null || url == null) null else {
                ReleaseInfo(build, url, asset["size"]?.jsonPrimitive?.longOrNull ?: 0, release["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim())
            }
        }.getOrNull()

        fun explain(code: Int): String = when (code) {
            401 -> "GitHub rejected the token (expired or mistyped)."
            403 -> "GitHub refused: the token may lack read access to the repository's contents, or too many checks were made."
            404 -> "GitHub found no release: the token may not cover this repository, or nothing has been built yet."
            else -> "GitHub answered with error $code."
        }
    }
}
