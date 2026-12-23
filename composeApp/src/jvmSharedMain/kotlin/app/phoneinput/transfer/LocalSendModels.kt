package app.phoneinput.transfer

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress

internal enum class TransferDirection(val label: String) {
    Send("发送"),
    Receive("接收"),
}

internal enum class TransferStatus(val label: String) {
    Waiting("等待中"),
    Active("传输中"),
    Completed("已完成"),
    Cancelled("已取消"),
    Rejected("已拒绝"),
    Failed("失败"),
}

internal data class PeerEntry(
    val info: PeerInfo,
    val address: String,
    val lastSeenMs: Long,
    val online: Boolean = true,
) {
    val key: String get() = info.fingerprint
    val alias: String get() = info.alias
    val deviceType: String get() = info.deviceType
    val deviceModel: String get() = info.deviceModel
    val port: Int get() = info.port
    val protocol: String get() = info.protocol
}

/** 待发送队列条目；[sourceRef] 由平台层解释（桌面为文件路径，安卓为 content:// URI 字符串）。 */
internal data class QueuedItem(
    val id: String,
    val displayName: String,
    val relativePath: String,
    val size: Long,
    val mimeType: String = "application/octet-stream",
    val isText: Boolean = false,
    val textContent: String? = null,
    val sourceRef: String? = null,
) {
    fun toMeta(): TransferFileMeta = TransferFileMeta(
        id = id,
        fileName = relativePath,
        size = size,
        fileType = mimeType,
        preview = if (isText) textContent else null,
    )
}

internal data class IncomingOffer(
    val sessionId: String,
    val sender: PeerInfo,
    val senderAddress: String,
    val files: List<TransferFileMeta>,
) {
    val totalSize: Long get() = files.sumOf { it.size.coerceAtLeast(0L) }
    val isTextOnly: Boolean get() = files.isNotEmpty() && files.all { it.isTextMessage }
    val firstTextPreview: String? get() = files.firstOrNull { it.isTextMessage }?.preview
}

internal data class TransferTaskState(
    val key: String,
    val sessionId: String,
    val fileId: String,
    val direction: TransferDirection,
    val peerAlias: String,
    val fileName: String,
    val size: Long,
    val transferred: Long = 0L,
    val speedBps: Long = 0L,
    val etaSeconds: Long = -1L,
    val status: TransferStatus = TransferStatus.Waiting,
    val error: String? = null,
    val savedLocation: String? = null,
    val isText: Boolean = false,
    val textContent: String? = null,
) {
    val progress: Float
        get() = when {
            status == TransferStatus.Completed -> 1f
            size <= 0L -> if (status == TransferStatus.Active) 0.5f else 0f
            else -> (transferred.toFloat() / size.toFloat()).coerceIn(0f, 1f)
        }
    val finished: Boolean
        get() = status == TransferStatus.Completed || status == TransferStatus.Cancelled ||
            status == TransferStatus.Rejected || status == TransferStatus.Failed
}

internal data class TransferHistoryItem(
    val id: String,
    val direction: TransferDirection,
    val peerAlias: String,
    val fileName: String,
    val size: Long,
    val timestampMs: Long,
    val status: TransferStatus,
    val savedLocation: String? = null,
    val isText: Boolean = false,
    val textContent: String? = null,
    val error: String? = null,
)

internal data class TransferSettings(
    val alias: String,
    val autoAccept: Boolean,
    val savePathDisplay: String,
    val fingerprint: String,
)

internal data class TransferUiState(
    val alias: String = "",
    val deviceType: String = "desktop",
    val deviceModel: String = "",
    val lanAddresses: List<String> = emptyList(),
    val listenPort: Int = LOCALSEND_PORT,
    val serverRunning: Boolean = false,
    val serverError: String? = null,
    val portFallback: Boolean = false,
    val autoAccept: Boolean = false,
    val savePathDisplay: String = "",
    val peers: List<PeerEntry> = emptyList(),
    val scanning: Boolean = false,
    val queue: List<QueuedItem> = emptyList(),
    val incomingOffer: IncomingOffer? = null,
    val tasks: List<TransferTaskState> = emptyList(),
    val history: List<TransferHistoryItem> = emptyList(),
    val notice: String? = null,
) {
    val queueTotalSize: Long get() = queue.sumOf { it.size.coerceAtLeast(0L) }
    val activeCount: Int get() = tasks.count { !it.finished }
    val hasBadge: Boolean get() = incomingOffer != null || activeCount > 0
}

/** 接收文件写入句柄：先写入临时位置，成功后再提交为正式文件，取消/异常时丢弃。 */
internal interface IncomingWriter : Closeable {
    val output: OutputStream
    /** 完成写入并移动到最终位置，返回可读的保存路径/说明。 */
    fun commit(): String
    /** 放弃写入并删除临时文件。 */
    fun abort()
    override fun close() = abort()
}

internal interface TransferPlatform {
    val deviceType: String
    val deviceModel: String
    val canOpenFolder: Boolean
    val canRevealFile: Boolean

    fun loadSettings(): TransferSettings
    fun saveAlias(alias: String)
    fun saveAutoAccept(enabled: Boolean)
    fun loadHistory(): List<TransferHistoryItem>
    fun saveHistory(items: List<TransferHistoryItem>)

    fun lanAddresses(): List<String>
    /** 已知随心控设备 IP，刷新时优先探测以加快局域网发现。 */
    fun extraProbeAddresses(): List<String> = emptyList()
    /** 除常规局域网段外额外允许访问本机 53317 端口的地址（如直连白名单对端）。 */
    fun isExtraAllowedPeer(address: InetAddress): Boolean = false

    fun hasSpaceFor(bytes: Long): Boolean
    fun prepareIncomingWriter(relativePath: String, size: Long, mimeType: String): IncomingWriter
    fun openOutgoingStream(item: QueuedItem): InputStream

    fun acquireMulticastLock() {}
    fun releaseMulticastLock() {}

    fun copyText(text: String) {}
    fun openSaveFolder() {}
    fun revealFile(location: String) {}

    fun logInfo(message: String) {}
    fun logWarn(message: String, error: Throwable? = null) {}
}
