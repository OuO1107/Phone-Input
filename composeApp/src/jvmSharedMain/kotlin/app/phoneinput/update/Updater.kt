package app.phoneinput.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/**
 * Checks GitHub for a newer release, downloads the file for this platform, verifies it against the
 * release's SHA256SUMS.txt and hands it to the platform installer. Shared by Android and desktop;
 * each passes how to pick its asset and how to install it.
 */
class Updater(
    /** Null for development builds: updates stay [UpdateState.Disabled]. */
    val currentVersion: AppVersion?,
    private val downloadDir: File,
    private val scope: CoroutineScope,
    /** The asset this installation can update itself from, or null (the user gets a link to the page). */
    private val pickAsset: (Release) -> ReleaseAsset?,
    /** Starts installing [file]. Throws with a user-facing message on failure. */
    private val install: (file: File, release: Release) -> Unit,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val _state = MutableStateFlow<UpdateState>(if (currentVersion == null) UpdateState.Disabled else UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private var job: Job? = null
    private var downloaded: File? = null

    /** Looks for a newer release; with [autoDownload] it is downloaded right away so installing is one click. */
    fun check(autoDownload: Boolean) {
        val current = currentVersion ?: return
        if (job?.isActive == true) return
        when (_state.value) {
            is UpdateState.Ready, is UpdateState.Installing -> return
            else -> {}
        }
        job = scope.launch(Dispatchers.IO) {
            _state.value = UpdateState.Checking
            val release = try {
                fetchLatest()
            } catch (e: IOException) {
                log("Update check failed", e)
                _state.value = UpdateState.Failed("Couldn't check for updates. Check your internet connection.")
                return@launch
            }
            if (release == null || release.version <= current) {
                _state.value = UpdateState.UpToDate
                return@launch
            }
            val asset = pickAsset(release)
            log("Update available: ${release.version} (asset ${asset?.name})", null)
            _state.value = UpdateState.Available(release, asset)
            if (autoDownload && asset != null) downloadNow(release, asset)
        }
    }

    /** Downloads the update found by [check]. */
    fun download() {
        val available = _state.value as? UpdateState.Available ?: return
        val asset = available.asset ?: return
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { downloadNow(available.release, asset) }
    }

    /** Installs the downloaded update. On desktop the installer restarts the app. */
    fun install() {
        val ready = _state.value as? UpdateState.Ready ?: return
        val file = downloaded ?: return
        _state.value = UpdateState.Installing(ready.release)
        try {
            install(file, ready.release)
        } catch (e: Exception) {
            log("Update install failed", e)
            _state.value = UpdateState.Failed(e.message ?: "Couldn't install the update.")
        }
    }

    /** The platform installer gave up (e.g. the user cancelled); go back to "ready to install". */
    fun installFailed(message: String?) {
        val installing = _state.value as? UpdateState.Installing ?: return
        _state.value = if (message == null) UpdateState.Ready(installing.release) else UpdateState.Failed(message)
    }

    private fun downloadNow(release: Release, asset: ReleaseAsset) {
        _state.value = UpdateState.Downloading(release, null)
        try {
            val checksums = release.asset(ReleaseFeed.CHECKSUMS)?.let { ReleaseFeed.parseChecksums(fetchText(it.url)) }.orEmpty()
            val expected = checksums[asset.name] ?: throw IOException("This release has no checksum for ${asset.name}.")
            downloadDir.mkdirs()
            // Drop older downloads; keep everything else (the desktop installer's script and log live here).
            downloadDir.listFiles()
                ?.filter { it.name != asset.name && it.extension in setOf("apk", "exe", "msi", "deb", "rpm", "part") }
                ?.forEach { it.delete() }
            val target = File(downloadDir, asset.name)
            if (!target.isFile || sha256(target) != expected) {
                downloadFile(asset, target) { p -> _state.value = UpdateState.Downloading(release, p) }
                if (sha256(target) != expected) {
                    target.delete()
                    throw IOException("The download was damaged. Try again.")
                }
            }
            downloaded = target
            log("Update ${release.version} downloaded and verified: $target", null)
            _state.value = UpdateState.Ready(release)
        } catch (e: IOException) {
            log("Update download failed", e)
            _state.value = UpdateState.Failed(e.message ?: "Couldn't download the update.")
        }
    }

    private fun fetchLatest(): Release? {
        val apiFailure = try {
            val res = openFollowing(ReleaseFeed.LATEST_API, mapOf("Accept" to "application/vnd.github+json"))
            try {
                when (res.conn.responseCode) {
                    200 -> return ReleaseFeed.parse(res.conn.inputStream.bufferedReader().readText())
                    404 -> return null // no releases yet
                    else -> IOException("GitHub answered HTTP ${res.conn.responseCode}")
                }
            } finally {
                res.conn.disconnect()
            }
        } catch (e: IOException) {
            e
        }
        log("GitHub API unavailable (${apiFailure.message}); trying the release page", apiFailure)
        return try {
            fetchLatestFromPage()
        } catch (e: IOException) {
            log("Release page fallback failed", e)
            throw apiFailure
        }
    }

    /** API 限流或不可用时，从 releases/latest 的跳转和附件片段读出最新版本。 */
    private fun fetchLatestFromPage(): Release? {
        val latest = openFollowing(ReleaseFeed.RELEASES_PAGE)
        val (pageUrl, tag) = try {
            val code = latest.conn.responseCode
            if (code != 200) throw IOException("Release page answered HTTP $code")
            val tag = ReleaseFeed.tagFromReleaseUrl(latest.finalUrl) ?: return null
            latest.finalUrl to tag
        } finally {
            latest.conn.disconnect()
        }
        val expanded = runCatching { fetchText(ReleaseFeed.expandedAssetsUrl(tag)) }.getOrNull()
        val html = expanded ?: fetchText(pageUrl)
        return ReleaseFeed.parseExpandedAssets(html, tag, pageUrl)
    }

    private fun fetchText(url: String): String {
        val res = openFollowing(url)
        try {
            if (res.conn.responseCode != 200) throw IOException("Download failed (HTTP ${res.conn.responseCode}).")
            return res.conn.inputStream.bufferedReader().readText()
        } finally {
            res.conn.disconnect()
        }
    }

    private fun downloadFile(asset: ReleaseAsset, target: File, onProgress: (Float?) -> Unit) {
        val res = openFollowing(asset.url)
        try {
            val conn = res.conn
            if (conn.responseCode != 200) throw IOException("Download failed (HTTP ${conn.responseCode}).")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: asset.size.takeIf { it > 0 }
            val tmp = File(target.path + ".part")
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastReported = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val percent = total?.let { (100 * done / it).toInt() } ?: -1
                        if (percent != lastReported) {
                            lastReported = percent
                            onProgress(total?.let { done.toFloat() / it })
                        }
                    }
                }
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) throw IOException("Couldn't save the update.")
            }
        } finally {
            res.conn.disconnect()
        }
    }

    private data class HttpResult(val conn: HttpURLConnection, val finalUrl: String)

    private fun openFollowing(url: String, headers: Map<String, String> = emptyMap()): HttpResult {
        var current = url
        repeat(MAX_REDIRECTS + 1) { hop ->
            val conn = (URI(current).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "FreeControl/${currentVersion ?: "dev"}")
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            val code = conn.responseCode
            if (code in 301..308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || hop == MAX_REDIRECTS) throw IOException("Too many redirects.")
                current = URI(current).resolve(location).toString()
            } else {
                return HttpResult(conn, current)
            }
        }
        throw IOException("Too many redirects.")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** How often a running app looks for updates. GitHub allows 60 unauthenticated API calls per hour. */
        const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
        private const val MAX_REDIRECTS = 5
    }
}
