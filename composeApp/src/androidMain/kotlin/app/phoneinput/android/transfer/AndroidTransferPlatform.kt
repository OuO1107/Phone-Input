package app.phoneinput.android.transfer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.app.DownloadManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import app.phoneinput.android.AppSettings
import app.phoneinput.android.stream.StreamController
import app.phoneinput.transfer.*
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

/**
 * 手机端 LocalSend 平台单例宿主：绑定 applicationContext，避免切页或旋转屏幕中断收件。
 */
internal object AndroidTransferHost {
    @Volatile var platform: AndroidTransferPlatform? = null
        private set
    @Volatile var service: LocalSendService? = null
        private set

    @Synchronized
    fun ensureStarted(context: Context, settings: AppSettings): LocalSendService {
        service?.let { return it }
        val appCtx = context.applicationContext
        val plat = AndroidTransferPlatform(appCtx, settings)
        val svc = LocalSendService(plat)
        platform = plat
        service = svc
        svc.start()
        return svc
    }

    @Synchronized
    fun stop() {
        runCatching { service?.close() }
        service = null
        platform = null
    }
}

/**
 * 手机端 LocalSend 平台适配：
 * - 默认保存到系统「下载/FreeControl」（Android 10+ 走 MediaStore，免存储权限）；
 * - 用户选择自定义目录后走 SAF DocumentTree（持久化权限，记住选择）。
 */
internal class AndroidTransferPlatform(
    private val context: Context,
    private val settings: AppSettings,
) : TransferPlatform {
    override val deviceType: String = "mobile"
    override val deviceModel: String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() }.distinct().joinToString(" ").ifBlank { "Android" }
    override val canOpenFolder: Boolean = true
    override val canRevealFile: Boolean = false

    private val historyFile = File(context.filesDir, "transfer-history.json")
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun loadSettings(): TransferSettings {
        val defaultName = runCatching {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL.ifBlank { "Android 手机" }
        val alias = settings.localSendAlias?.takeIf { it.isNotBlank() } ?: defaultName
        val fingerprint = settings.clientId
        return TransferSettings(
            alias = alias,
            autoAccept = settings.localSendAutoAccept.value,
            savePathDisplay = savePathDisplay(),
            fingerprint = fingerprint,
        )
    }

    override fun saveAlias(alias: String) {
        settings.localSendAlias = alias
    }

    override fun saveAutoAccept(enabled: Boolean) {
        settings.localSendAutoAccept.set(enabled)
    }

    fun savePathDisplay(): String {
        val label = settings.localSendSaveLabel?.takeIf { it.isNotBlank() }
        val uri = settings.localSendSaveUri?.takeIf { it.isNotBlank() }
        if (uri != null) return label ?: uri
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "下载/FreeControl（系统下载目录）"
        } else {
            (context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir)
                .absolutePath + "/FreeControl"
        }
    }

    fun setSaveTreeUri(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
        val display = runCatching {
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val tail = docId.substringAfter(':').trim('/')
            if (tail.isNotBlank()) "自定义目录：$tail" else "自定义目录：$docId"
        }.getOrDefault(uri.toString())
        settings.localSendSaveUri = uri.toString()
        settings.localSendSaveLabel = display
        AndroidTransferHost.service?.refreshSavePath(display)
    }

    override fun loadHistory(): List<TransferHistoryItem> {
        if (!historyFile.isFile) return emptyList()
        return runCatching { TransferHistoryCodec.decode(historyFile.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
    }

    override fun saveHistory(items: List<TransferHistoryItem>) {
        runCatching {
            val temp = File(context.filesDir, "${historyFile.name}.tmp")
            temp.writeText(TransferHistoryCodec.encode(items), Charsets.UTF_8)
            if (historyFile.exists()) historyFile.delete()
            if (!temp.renameTo(historyFile)) {
                historyFile.writeText(TransferHistoryCodec.encode(items), Charsets.UTF_8)
                temp.delete()
            }
        }.onFailure { Log.w(TAG, "保存互传历史失败: ${it.message}") }
    }

    override fun lanAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    }.getOrDefault(emptyList())

    override fun extraProbeAddresses(): List<String> {
        val connected = StreamController.state.value.host?.address
        val saved = settings.savedHosts.value.map { it.address }
        return listOfNotNull(connected).plus(saved).filter { it.isNotBlank() }.distinct()
    }

    override fun hasSpaceFor(bytes: Long): Boolean = runCatching {
        StatFs(context.filesDir.absolutePath).availableBytes >= bytes
    }.getOrDefault(true)

    override fun prepareIncomingWriter(relativePath: String, size: Long, mimeType: String): IncomingWriter {
        val segments = safeRelativePath(relativePath) ?: throw IllegalArgumentException("非法文件路径")
        val treeUriRaw = settings.localSendSaveUri?.takeIf { it.isNotBlank() }
        if (treeUriRaw != null) {
            return createSafWriter(Uri.parse(treeUriRaw), segments, mimeType)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            createMediaStoreWriter(segments, mimeType)
        } else {
            createLegacyFileWriter(segments)
        }
    }

    private fun createSafWriter(treeUri: Uri, segments: List<String>, mimeType: String): IncomingWriter {
        val resolver = context.contentResolver
        var parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
        for (folder in segments.dropLast(1)) {
            parentDocId = findOrCreateSafFolder(treeUri, parentDocId, folder)
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val fileUri = DocumentsContract.createDocument(resolver, parentUri, mimeType.ifBlank { "application/octet-stream" }, segments.last())
            ?: throw IOException("无法在所选目录创建文件，请重新授权保存路径")
        val output = resolver.openOutputStream(fileUri)
            ?: throw IOException("无法打开目标文件写入流")
        return object : IncomingWriter {
            private var done = false
            override val output: OutputStream = output
            override fun commit(): String {
                if (done) return ""
                done = true
                output.flush()
                output.close()
                return "${settings.localSendSaveLabel ?: "自定义目录"}/${segments.joinToString("/")}"
            }
            override fun abort() {
                if (done) return
                done = true
                runCatching { output.close() }
                runCatching { DocumentsContract.deleteDocument(resolver, fileUri) }
            }
        }
    }

    private fun findOrCreateSafFolder(treeUri: Uri, parentDocId: String, name: String): String {
        val resolver = context.contentResolver
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                if (nameIdx >= 0 && cursor.getString(nameIdx) == name &&
                    mimeIdx >= 0 && cursor.getString(mimeIdx) == DocumentsContract.Document.MIME_TYPE_DIR
                ) {
                    return cursor.getString(idIdx)
                }
            }
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val created = DocumentsContract.createDocument(resolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name)
            ?: throw IOException("无法创建子目录：$name")
        return DocumentsContract.getDocumentId(created)
    }

    private fun createMediaStoreWriter(segments: List<String>, mimeType: String): IncomingWriter {
        val resolver = context.contentResolver
        val subFolders = segments.dropLast(1)
        val relPath = buildString {
            append(Environment.DIRECTORY_DOWNLOADS).append("/FreeControl")
            if (subFolders.isNotEmpty()) append('/').append(subFolders.joinToString("/"))
            append('/')
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, segments.last())
            put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法写入系统下载目录")
        val output = resolver.openOutputStream(uri)
            ?: run {
                runCatching { resolver.delete(uri, null, null) }
                throw IOException("无法打开下载文件写入流")
            }
        return object : IncomingWriter {
            private var done = false
            override val output: OutputStream = output
            override fun commit(): String {
                if (done) return ""
                done = true
                output.flush()
                output.close()
                val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, ready, null, null)
                return "$relPath${segments.last()}"
            }
            override fun abort() {
                if (done) return
                done = true
                runCatching { output.close() }
                runCatching { resolver.delete(uri, null, null) }
            }
        }
    }

    private fun createLegacyFileWriter(segments: List<String>): IncomingWriter {
        val root = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "FreeControl")
        val parent = segments.dropLast(1).fold(root) { acc, seg -> File(acc, seg) }
        parent.mkdirs()
        val temp = File.createTempFile(".localsend-", ".part", parent)
        val stream = temp.outputStream()
        return object : IncomingWriter {
            private var done = false
            override val output: OutputStream = stream
            override fun commit(): String {
                if (done) return ""
                done = true
                stream.flush()
                stream.close()
                val name = segments.last()
                val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
                for (i in 0..9999) {
                    val candidate = File(parent, if (i == 0) name else name.take(dot) + " ($i)" + name.substring(dot))
                    if (!candidate.exists() && temp.renameTo(candidate)) return candidate.absolutePath
                }
                throw IOException("同名文件过多")
            }
            override fun abort() {
                if (done) return
                done = true
                runCatching { stream.close() }
                runCatching { temp.delete() }
            }
        }
    }

    override fun openOutgoingStream(item: QueuedItem): InputStream {
        val ref = requireNotNull(item.sourceRef) { "缺少源文件" }
        return context.contentResolver.openInputStream(Uri.parse(ref))
            ?: throw IOException("无法读取所选文件：${item.displayName}")
    }

    override fun acquireMulticastLock() {
        runCatching {
            val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (multicastLock == null) {
                multicastLock = wifi.createMulticastLock("freecontrol-localsend").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) multicastLock?.acquire()
        }
    }

    override fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
    }

    override fun copyText(text: String) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        manager.setPrimaryClip(ClipData.newPlainText("随心控互传", text))
    }

    override fun openSaveFolder() {
        runCatching {
            val intent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    override fun logInfo(message: String) {
        Log.i(TAG, message)
    }

    override fun logWarn(message: String, error: Throwable?) {
        Log.w(TAG, message, error)
    }

    /** 将系统文件多选器返回的 URI 转为待发送队列条目。 */
    fun itemsFromDocumentUris(uris: List<Uri>): List<QueuedItem> = uris.mapNotNull { uri ->
        var name = "文件"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val s = c.getColumnIndex(OpenableColumns.SIZE)
                if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
            }
        }
        val actualSize = if (size >= 0) size else runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
        if (actualSize < 0) return@mapNotNull null
        val safe = sanitizeSegment(name)
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        QueuedItem(
            id = UUID.randomUUID().toString(),
            displayName = name,
            relativePath = safe,
            size = actualSize,
            mimeType = mime,
            sourceRef = uri.toString(),
        )
    }

    /** 递归枚举 SAF 文件夹树内的所有文件并保留相对路径。 */
    fun itemsFromTreeUri(treeUri: Uri): List<QueuedItem> {
        val resolver = context.contentResolver
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return emptyList()
        val rootName = sanitizeSegment(rootDocId.substringAfter(':').substringAfterLast('/').ifBlank { "文件夹" })
        val out = mutableListOf<QueuedItem>()
        fun walk(docId: String, prefix: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                ),
                null, null, null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val cid = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val cname = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else "文件"
                    val cmime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else "application/octet-stream"
                    val csize = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val safeName = sanitizeSegment(cname)
                    val rel = "$prefix/$safeName"
                    if (cmime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(cid, rel)
                    } else if (csize >= 0L) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cid)
                        if (safeRelativePath(rel) != null) {
                            out += QueuedItem(
                                id = UUID.randomUUID().toString(),
                                displayName = cname,
                                relativePath = rel,
                                size = csize,
                                mimeType = cmime,
                                sourceRef = docUri.toString(),
                            )
                        }
                    }
                }
            }
        }
        walk(rootDocId, rootName)
        return out
    }

    private fun sanitizeSegment(raw: String): String {
        val cleaned = raw.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_").trimEnd(' ', '.')
        return cleaned.ifBlank { "_" }.take(200)
    }

    companion object {
        private const val TAG = "LocalSend"
    }
}
