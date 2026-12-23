package app.phoneinput.desktop.share

import app.phoneinput.desktop.Log
import app.phoneinput.desktop.net.HostInfo
import app.phoneinput.desktop.net.OfficeAccess
import app.phoneinput.transfer.*
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.prefs.Preferences
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/**
 * 电脑端 LocalSend 平台适配：持久化设置、历史记录、保存目录、文件/文件夹选择与系统剪贴板。
 */
internal class DesktopTransferPlatform(
    private val hostName: String,
    private val prefs: Preferences = Preferences.userRoot().node("app/phoneinput"),
    private val historyFile: File = defaultHistoryFile(),
    private val connectedPeerIps: () -> List<String> = { emptyList() },
) : TransferPlatform {
    override val deviceType: String = "desktop"
    override val deviceModel: String = System.getProperty("os.name").orEmpty().ifBlank { "Desktop" }
    override val canOpenFolder: Boolean = true
    override val canRevealFile: Boolean = true

    override fun loadSettings(): TransferSettings {
        val fingerprint = prefs.get(KEY_FINGERPRINT, null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { prefs.put(KEY_FINGERPRINT, it); runCatching { prefs.flush() } }
        val alias = prefs.get(KEY_ALIAS, null)?.takeIf { it.isNotBlank() } ?: hostName
        val autoAccept = prefs.getBoolean(KEY_AUTO_ACCEPT, false)
        return TransferSettings(
            alias = alias,
            autoAccept = autoAccept,
            savePathDisplay = saveDir().toAbsolutePath().toString(),
            fingerprint = fingerprint,
        )
    }

    override fun saveAlias(alias: String) {
        prefs.put(KEY_ALIAS, alias)
        runCatching { prefs.flush() }
    }

    override fun saveAutoAccept(enabled: Boolean) {
        prefs.putBoolean(KEY_AUTO_ACCEPT, enabled)
        runCatching { prefs.flush() }
    }

    fun saveDir(): Path {
        val saved = prefs.get(KEY_SAVE_DIR, null)?.takeIf { it.isNotBlank() }
        if (saved != null) {
            val candidate = runCatching { Path.of(saved) }.getOrNull()
            if (candidate != null) return candidate
        }
        return downloads()
    }

    fun setSaveDir(dir: Path) {
        Files.createDirectories(dir)
        prefs.put(KEY_SAVE_DIR, dir.toAbsolutePath().toString())
        runCatching { prefs.flush() }
    }

    override fun loadHistory(): List<TransferHistoryItem> {
        if (!historyFile.isFile) return emptyList()
        return runCatching { TransferHistoryCodec.decode(historyFile.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
    }

    override fun saveHistory(items: List<TransferHistoryItem>) {
        runCatching {
            historyFile.parentFile?.mkdirs()
            val temp = File(historyFile.parentFile, "${historyFile.name}.tmp")
            temp.writeText(TransferHistoryCodec.encode(items), Charsets.UTF_8)
            if (historyFile.exists()) historyFile.delete()
            if (!temp.renameTo(historyFile)) {
                historyFile.writeText(TransferHistoryCodec.encode(items), Charsets.UTF_8)
                temp.delete()
            }
        }.onFailure { Log.w("保存互传历史失败: ${it.message}") }
    }

    override fun lanAddresses(): List<String> = HostInfo.lanAddresses()

    override fun extraProbeAddresses(): List<String> = connectedPeerIps()

    override fun isExtraAllowedPeer(address: InetAddress): Boolean = OfficeAccess.allowsDiscovery(address)

    override fun hasSpaceFor(bytes: Long): Boolean = runCatching {
        val dir = Files.createDirectories(saveDir())
        Files.getFileStore(dir).usableSpace >= bytes
    }.getOrDefault(true)

    override fun prepareIncomingWriter(relativePath: String, size: Long, mimeType: String): IncomingWriter {
        val segments = safeRelativePath(relativePath) ?: throw IllegalArgumentException("非法文件路径")
        val root = Files.createDirectories(saveDir()).toAbsolutePath().normalize()
        val parent = segments.dropLast(1).fold(root) { acc, seg -> acc.resolve(seg) }.normalize()
        require(parent.startsWith(root)) { "目标路径越界" }
        Files.createDirectories(parent)
        val fileName = segments.last()
        val temp = Files.createTempFile(parent, ".localsend-", ".part")
        val stream = Files.newOutputStream(temp)
        return object : IncomingWriter {
            private var done = false
            override val output: OutputStream = stream
            override fun commit(): String {
                if (done) return ""
                done = true
                stream.close()
                val dest = placeFile(temp, fileName)
                return dest.toAbsolutePath().toString()
            }
            override fun abort() {
                if (done) return
                done = true
                runCatching { stream.close() }
                runCatching { Files.deleteIfExists(temp) }
            }
        }
    }

    override fun openOutgoingStream(item: QueuedItem): InputStream {
        val ref = requireNotNull(item.sourceRef) { "缺少源文件路径" }
        return Files.newInputStream(Path.of(ref))
    }

    override fun copyText(text: String) {
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }

    override fun openSaveFolder() {
        runCatching {
            val dir = Files.createDirectories(saveDir()).toFile()
            Desktop.getDesktop().open(dir)
        }
    }

    override fun revealFile(location: String) {
        runCatching {
            val file = File(location)
            if (System.getProperty("os.name").startsWith("Windows") && file.exists()) {
                ProcessBuilder("explorer.exe", "/select,${file.absolutePath}").start()
            } else {
                val target = if (file.isFile) file.parentFile else file
                if (target != null && target.exists()) Desktop.getDesktop().open(target)
            }
        }
    }

    override fun logInfo(message: String) = Log.i(message)

    override fun logWarn(message: String, error: Throwable?) = Log.w(message, error)

    /** 弹出系统文件多选框，回调返回待发送队列条目。 */
    fun pickFiles(onPicked: (List<QueuedItem>) -> Unit) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser(saveDir().toFile()).apply {
                dialogTitle = "选择要发送的文件"
                isMultiSelectionEnabled = true
                fileSelectionMode = JFileChooser.FILES_ONLY
            }
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                val items = chooser.selectedFiles.orEmpty()
                    .filter { it.isFile }
                    .mapNotNull { file -> fileToQueuedItem(file, file.name) }
                onPicked(items)
            }
        }
    }

    /** 弹出系统文件夹选择框，递归枚举文件并保留相对路径。 */
    fun pickFolderToSend(onPicked: (List<QueuedItem>) -> Unit) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser(saveDir().toFile()).apply {
                dialogTitle = "选择要发送的文件夹"
                isMultiSelectionEnabled = false
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            }
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                val folder = chooser.selectedFile ?: return@invokeLater
                if (!folder.isDirectory) return@invokeLater
                val items = collectFolderItems(folder)
                onPicked(items)
            }
        }
    }

    /** 弹出接收保存目录选择框。 */
    fun pickSaveDirectory(onPicked: (Path) -> Unit) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser(saveDir().toFile()).apply {
                dialogTitle = "选择接收文件保存目录"
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            }
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                val dir = chooser.selectedFile ?: return@invokeLater
                runCatching {
                    val path = dir.toPath()
                    setSaveDir(path)
                    onPicked(path)
                }.onFailure { Log.w("更新保存目录失败: ${it.message}") }
            }
        }
    }

    companion object {
        private const val KEY_FINGERPRINT = "localSendFingerprint"
        private const val KEY_ALIAS = "localSendAlias"
        private const val KEY_AUTO_ACCEPT = "localSendAutoAccept"
        private const val KEY_SAVE_DIR = "localSendSaveDir"

        private fun defaultHistoryFile(): File {
            val base = System.getenv("LOCALAPPDATA")?.let { File(it, "FreeControl") }
                ?: File(System.getProperty("user.home"), ".local/state/freecontrol")
            return File(base, "transfer-history.json")
        }

        internal fun collectFolderItems(folder: File): List<QueuedItem> {
            val rootName = sanitizeSegment(folder.name.ifBlank { "folder" })
            val rootPath = folder.toPath().toAbsolutePath().normalize()
            val items = mutableListOf<QueuedItem>()
            Files.walk(rootPath).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { path ->
                    val rel = rootPath.relativize(path).toString().replace(File.separatorChar, '/')
                    val sanitizedRel = rel.split('/').joinToString("/") { sanitizeSegment(it) }
                    fileToQueuedItem(path.toFile(), "$rootName/$sanitizedRel")?.let { items += it }
                }
            }
            return items
        }

        private fun fileToQueuedItem(file: File, relativePath: String): QueuedItem? {
            if (!file.isFile || !file.canRead()) return null
            val safe = safeRelativePath(relativePath)?.joinToString("/") ?: return null
            val mime = runCatching { Files.probeContentType(file.toPath()) }.getOrNull() ?: "application/octet-stream"
            return QueuedItem(
                id = UUID.randomUUID().toString(),
                displayName = file.name,
                relativePath = safe,
                size = file.length(),
                mimeType = mime,
                sourceRef = file.absolutePath,
            )
        }

        private fun sanitizeSegment(raw: String): String {
            val cleaned = raw.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_").trimEnd(' ', '.')
            return cleaned.ifBlank { "_" }.take(200)
        }
    }
}
