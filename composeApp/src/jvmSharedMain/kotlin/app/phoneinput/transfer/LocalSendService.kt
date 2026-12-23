package app.phoneinput.transfer

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.Closeable
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 随心控「文件互传」核心状态机（电脑端与手机端共用）。
 */
internal class LocalSendService(
    private val platform: TransferPlatform,
    private val preferredPort: Int = LOCALSEND_PORT,
    private val enableDiscovery: Boolean = true,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initial = platform.loadSettings()
    private val fingerprint = initial.fingerprint

    private val _state = MutableStateFlow(
        TransferUiState(
            alias = initial.alias,
            deviceType = platform.deviceType,
            deviceModel = platform.deviceModel,
            lanAddresses = platform.lanAddresses(),
            listenPort = preferredPort,
            autoAccept = initial.autoAccept,
            savePathDisplay = initial.savePathDisplay,
            history = platform.loadHistory(),
        ),
    )
    val state: StateFlow<TransferUiState> = _state.asStateFlow()

    private class SpeedTracker(
        var lastTimeMs: Long = System.currentTimeMillis(),
        var lastBytes: Long = 0L,
        var emaBps: Double = 0.0,
    ) {
        fun update(bytes: Long, size: Long): Pair<Long, Long> {
            val now = System.currentTimeMillis()
            val dt = now - lastTimeMs
            if (dt >= 120L || bytes >= size) {
                val delta = (bytes - lastBytes).coerceAtLeast(0L)
                val instant = if (dt > 0L) delta * 1000.0 / dt else 0.0
                if (instant > 0.0) {
                    emaBps = if (emaBps <= 0.0) instant else emaBps * 0.65 + instant * 0.35
                }
                lastTimeMs = now
                lastBytes = bytes
            }
            val bps = emaBps.toLong()
            val eta = if (bps > 0L) ((size - bytes).coerceAtLeast(0L) / bps) else -1L
            return bps to eta
        }
    }

    private class OutgoingControl(
        val peer: PeerEntry,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var sessionId: String? = null,
        @Volatile var socket: Socket? = null,
    )

    private val peersMap = ConcurrentHashMap<String, PeerEntry>()
    private val incomingDecisions = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val outgoingControls = ConcurrentHashMap<String, OutgoingControl>()
    private val trackers = ConcurrentHashMap<String, SpeedTracker>()
    private val historyLock = Any()

    private var server: LocalSendServer? = null
    private var discovery: LocalSendDiscovery? = null
    private var started = false

    fun selfInfo(): PeerInfo {
        val st = _state.value
        return PeerInfo(
            alias = st.alias.ifBlank { platform.deviceModel.ifBlank { "随心控设备" } },
            version = PROTOCOL_VERSION,
            deviceModel = platform.deviceModel,
            deviceType = platform.deviceType,
            fingerprint = fingerprint,
            port = st.listenPort,
            protocol = "http",
            download = false,
        )
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        val httpServer = LocalSendServer(
            preferredPort = preferredPort,
            selfInfo = ::selfInfo,
            autoAccept = { _state.value.autoAccept },
            isExtraAllowedPeer = platform::isExtraAllowedPeer,
            hasSpaceFor = platform::hasSpaceFor,
            prepareWriter = platform::prepareIncomingWriter,
            onPeerSeen = ::recordPeer,
            onOfferAwaitDecision = ::awaitOfferDecision,
            onOfferDismissed = ::dismissOffer,
            onFileStatus = ::handleIncomingStatus,
            onFileProgress = { sid, fid, bytes -> updateTaskProgress(taskKey(TransferDirection.Receive, sid, fid), bytes) },
            logWarn = platform::logWarn,
        )
        try {
            val port = httpServer.bindAndStart()
            server = httpServer
            _state.update {
                it.copy(
                    listenPort = port,
                    serverRunning = true,
                    serverError = null,
                    portFallback = preferredPort != 0 && port != preferredPort,
                    lanAddresses = platform.lanAddresses(),
                )
            }
            platform.logInfo("LocalSend 服务已监听端口 $port")
        } catch (e: Exception) {
            _state.update { it.copy(serverRunning = false, serverError = "互传服务启动失败：${e.message}") }
            platform.logWarn("LocalSend 服务启动失败", e)
            return
        }

        if (enableDiscovery) {
            discovery = LocalSendDiscovery(
                selfInfo = ::selfInfo,
                lanAddresses = platform::lanAddresses,
                extraProbeAddresses = platform::extraProbeAddresses,
                onPeerSeen = ::recordPeer,
                onScanningChanged = { scanning -> _state.update { it.copy(scanning = scanning) } },
                acquireMulticastLock = platform::acquireMulticastLock,
                releaseMulticastLock = platform::releaseMulticastLock,
                logWarn = platform::logWarn,
            ).also { it.start() }

            scope.launch {
                while (isActive) {
                    delay(15_000L)
                    refreshOnlineStatus()
                }
            }
        }
    }

    fun refreshPeers() {
        _state.update { it.copy(lanAddresses = platform.lanAddresses()) }
        refreshOnlineStatus()
        discovery?.refresh(scanSubnet = true)
    }

    fun refreshSavePath(display: String) {
        _state.update { it.copy(savePathDisplay = display) }
    }

    fun addManualPeer(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        val (host, port) = parseHostPort(trimmed) ?: run {
            showNotice("地址格式无效，请输入如 192.168.1.20 或 192.168.1.20:53317")
            return
        }
        scope.launch {
            _state.update { it.copy(scanning = true) }
            try {
                val me = selfInfo()
                // 先尝试 HTTP，再尝试 HTTPS（兼容默认开启加密的官方 LocalSend App）。
                val httpReply = sendRegister(host, port, "http", me, connectTimeoutMs = 2_000, readTimeoutMs = 3_000)
                if (httpReply != null && httpReply.fingerprint != me.fingerprint) {
                    recordPeer(httpReply.copy(port = port, protocol = "http"), host)
                    showNotice("已找到设备：${httpReply.alias}")
                    return@launch
                }
                val httpsReply = sendRegister(host, port, "https", me, connectTimeoutMs = 2_000, readTimeoutMs = 3_000)
                if (httpsReply != null && httpsReply.fingerprint != me.fingerprint) {
                    recordPeer(httpsReply.copy(port = port, protocol = "https"), host)
                    showNotice("已找到设备：${httpsReply.alias}（HTTPS）")
                    return@launch
                }
                showNotice("未在 $host:$port 找到支持 LocalSend v2 的设备")
            } finally {
                _state.update { it.copy(scanning = false) }
            }
        }
    }

    fun setAlias(alias: String) {
        val clean = alias.trim().take(48)
        if (clean.isEmpty()) return
        platform.saveAlias(clean)
        _state.update { it.copy(alias = clean) }
        discovery?.refresh(scanSubnet = false)
    }

    fun setAutoAccept(enabled: Boolean) {
        platform.saveAutoAccept(enabled)
        _state.update { it.copy(autoAccept = enabled) }
    }

    fun addItems(items: List<QueuedItem>) {
        if (items.isEmpty()) return
        _state.update { st ->
            val existingRefs = st.queue.mapNotNull { it.sourceRef }.toSet()
            val added = items.filter { it.sourceRef == null || it.sourceRef !in existingRefs }
            st.copy(queue = st.queue + added)
        }
    }

    fun addText(text: String) {
        val clean = text.trimEnd()
        if (clean.isEmpty()) return
        val bytes = clean.encodeToByteArray()
        if (bytes.size > MAX_TEXT_MESSAGE_BYTES) {
            showNotice("文本过长，请不超过 2 MB")
            return
        }
        val item = QueuedItem(
            id = UUID.randomUUID().toString(),
            displayName = clean.lineSequence().firstOrNull().orEmpty().take(36).ifBlank { "文本消息" },
            relativePath = "message.txt",
            size = bytes.size.toLong(),
            mimeType = "text/plain",
            isText = true,
            textContent = clean,
        )
        _state.update { it.copy(queue = it.queue + item) }
    }

    fun removeQueueItem(id: String) {
        _state.update { it.copy(queue = it.queue.filterNot { item -> item.id == id }) }
    }

    fun clearQueue() {
        _state.update { it.copy(queue = emptyList()) }
    }

    fun sendTextNow(peer: PeerEntry, text: String) {
        val clean = text.trimEnd()
        if (clean.isEmpty()) return
        val bytes = clean.encodeToByteArray()
        if (bytes.size > MAX_TEXT_MESSAGE_BYTES) {
            showNotice("文本过长，请不超过 2 MB")
            return
        }
        val item = QueuedItem(
            id = UUID.randomUUID().toString(),
            displayName = clean.lineSequence().firstOrNull().orEmpty().take(36).ifBlank { "文本消息" },
            relativePath = "message.txt",
            size = bytes.size.toLong(),
            mimeType = "text/plain",
            isText = true,
            textContent = clean,
        )
        launchSend(peer, listOf(item))
    }

    fun sendQueueTo(peer: PeerEntry) {
        val snapshot = _state.value.queue
        if (snapshot.isEmpty()) {
            showNotice("请先选择文件、文件夹或输入文本")
            return
        }
        _state.update { it.copy(queue = emptyList()) }
        launchSend(peer, snapshot)
    }

    private fun launchSend(peer: PeerEntry, items: List<QueuedItem>) {
        val localSessionKey = "out-" + UUID.randomUUID().toString()
        val control = OutgoingControl(peer)
        outgoingControls[localSessionKey] = control
        val metas = items.map { it.toMeta() }
        val byId = items.associateBy { it.id }

        val initialTasks = items.map { item ->
            TransferTaskState(
                key = taskKey(TransferDirection.Send, localSessionKey, item.id),
                sessionId = localSessionKey,
                fileId = item.id,
                direction = TransferDirection.Send,
                peerAlias = peer.alias,
                fileName = if (item.isText) item.displayName else item.relativePath,
                size = item.size,
                status = TransferStatus.Waiting,
                isText = item.isText,
                textContent = item.textContent,
            )
        }
        _state.update { it.copy(tasks = initialTasks + it.tasks) }

        scope.launch {
            try {
                sendLocalSendSession(
                    peer = peer,
                    selfInfo = selfInfo(),
                    files = metas,
                    openStream = { fid ->
                        val item = byId.getValue(fid)
                        if (item.isText) (item.textContent.orEmpty().encodeToByteArray()).inputStream()
                        else platform.openOutgoingStream(item)
                    },
                    isCancelled = { control.cancelled.get() },
                    onSessionCreated = { sid -> control.sessionId = sid },
                    onSocketChanged = { sock -> control.socket = sock },
                    onFileStatus = { fid, status, error ->
                        val tKey = taskKey(TransferDirection.Send, localSessionKey, fid)
                        updateTaskStatus(tKey, status, error = error)
                        if (status == TransferStatus.Completed || status == TransferStatus.Cancelled ||
                            status == TransferStatus.Rejected || status == TransferStatus.Failed
                        ) {
                            trackers.remove(tKey)
                            val item = byId[fid]
                            if (item != null) {
                                appendHistory(
                                    TransferHistoryItem(
                                        id = UUID.randomUUID().toString(),
                                        direction = TransferDirection.Send,
                                        peerAlias = peer.alias,
                                        fileName = if (item.isText) item.displayName else item.relativePath,
                                        size = item.size,
                                        timestampMs = System.currentTimeMillis(),
                                        status = status,
                                        isText = item.isText,
                                        textContent = item.textContent,
                                        error = error,
                                    ),
                                )
                            }
                        }
                    },
                    onFileProgress = { fid, bytes ->
                        updateTaskProgress(taskKey(TransferDirection.Send, localSessionKey, fid), bytes)
                    },
                )
            } catch (e: Exception) {
                val st = if (control.cancelled.get()) TransferStatus.Cancelled else TransferStatus.Failed
                val msg = if (st == TransferStatus.Cancelled) "已取消" else (e.message ?: "发送失败")
                for (item in items) {
                    val tKey = taskKey(TransferDirection.Send, localSessionKey, item.id)
                    val existing = _state.value.tasks.firstOrNull { it.key == tKey }
                    if (existing != null && !existing.finished) {
                        updateTaskStatus(tKey, st, error = msg)
                        trackers.remove(tKey)
                        appendHistory(
                            TransferHistoryItem(
                                id = UUID.randomUUID().toString(),
                                direction = TransferDirection.Send,
                                peerAlias = peer.alias,
                                fileName = if (item.isText) item.displayName else item.relativePath,
                                size = item.size,
                                timestampMs = System.currentTimeMillis(),
                                status = st,
                                isText = item.isText,
                                textContent = item.textContent,
                                error = msg,
                            ),
                        )
                    }
                }
                if (st == TransferStatus.Failed) showNotice("发送给 ${peer.alias} 失败：$msg")
            } finally {
                outgoingControls.remove(localSessionKey)
            }
        }
    }

    fun acceptIncoming() {
        val offer = _state.value.incomingOffer ?: return
        incomingDecisions.remove(offer.sessionId)?.complete(true)
        _state.update { if (it.incomingOffer?.sessionId == offer.sessionId) it.copy(incomingOffer = null) else it }
    }

    fun rejectIncoming() {
        val offer = _state.value.incomingOffer ?: return
        incomingDecisions.remove(offer.sessionId)?.complete(false)
        _state.update { if (it.incomingOffer?.sessionId == offer.sessionId) it.copy(incomingOffer = null) else it }
    }

    fun cancelSession(sessionId: String) {
        val out = outgoingControls[sessionId]
        if (out != null) {
            if (out.cancelled.compareAndSet(false, true)) {
                runCatching { out.socket?.close() }
                val remoteSid = out.sessionId
                if (remoteSid != null) scope.launch { sendCancel(out.peer, remoteSid) }
            }
            return
        }
        server?.cancelSession(sessionId)
    }

    fun dismissFinishedTasks() {
        _state.update { it.copy(tasks = it.tasks.filterNot { t -> t.finished }) }
    }

    fun clearHistory() {
        synchronized(historyLock) {
            platform.saveHistory(emptyList())
            _state.update { it.copy(history = emptyList()) }
        }
    }

    fun copyText(text: String) {
        platform.copyText(text)
        showNotice("已复制到剪贴板")
    }

    fun openSaveFolder() = platform.openSaveFolder()

    fun revealFile(location: String) = platform.revealFile(location)

    fun clearNotice() {
        _state.update { it.copy(notice = null) }
    }

    private fun showNotice(message: String) {
        _state.update { it.copy(notice = message) }
    }

    private fun awaitOfferDecision(offer: IncomingOffer): CompletableDeferred<Boolean> {
        val deferred = CompletableDeferred<Boolean>()
        incomingDecisions[offer.sessionId] = deferred
        _state.update { it.copy(incomingOffer = offer) }
        return deferred
    }

    private fun dismissOffer(sessionId: String) {
        incomingDecisions.remove(sessionId)
        _state.update { if (it.incomingOffer?.sessionId == sessionId) it.copy(incomingOffer = null) else it }
    }

    private fun handleIncomingStatus(
        sessionId: String,
        meta: TransferFileMeta,
        sender: PeerInfo,
        status: TransferStatus,
        savedLocation: String?,
        textContent: String?,
        error: String?,
    ) {
        val tKey = taskKey(TransferDirection.Receive, sessionId, meta.id)
        val displayName = if (meta.isTextMessage) {
            (textContent ?: meta.preview).orEmpty().lineSequence().firstOrNull().orEmpty().take(36).ifBlank { "文本消息" }
        } else meta.fileName
        _state.update { st ->
            val exists = st.tasks.any { it.key == tKey }
            val updated = if (exists) {
                st.tasks.map { t ->
                    if (t.key != tKey) t else t.copy(
                        status = status,
                        transferred = if (status == TransferStatus.Completed) t.size else t.transferred,
                        speedBps = if (status == TransferStatus.Active) t.speedBps else 0L,
                        etaSeconds = if (status == TransferStatus.Completed) 0L else t.etaSeconds,
                        error = error,
                        savedLocation = savedLocation ?: t.savedLocation,
                        textContent = textContent ?: t.textContent,
                    )
                }
            } else {
                listOf(
                    TransferTaskState(
                        key = tKey,
                        sessionId = sessionId,
                        fileId = meta.id,
                        direction = TransferDirection.Receive,
                        peerAlias = sender.alias,
                        fileName = displayName,
                        size = meta.size,
                        transferred = if (status == TransferStatus.Completed) meta.size else 0L,
                        status = status,
                        error = error,
                        savedLocation = savedLocation,
                        isText = meta.isTextMessage,
                        textContent = textContent ?: meta.preview,
                    ),
                ) + st.tasks
            }
            st.copy(tasks = updated)
        }
        if (status == TransferStatus.Completed || status == TransferStatus.Cancelled ||
            status == TransferStatus.Rejected || status == TransferStatus.Failed
        ) {
            trackers.remove(tKey)
            appendHistory(
                TransferHistoryItem(
                    id = UUID.randomUUID().toString(),
                    direction = TransferDirection.Receive,
                    peerAlias = sender.alias,
                    fileName = displayName,
                    size = meta.size,
                    timestampMs = System.currentTimeMillis(),
                    status = status,
                    savedLocation = savedLocation,
                    isText = meta.isTextMessage,
                    textContent = textContent ?: meta.preview,
                    error = error,
                ),
            )
            if (status == TransferStatus.Completed) {
                showNotice(if (meta.isTextMessage) "收到来自 ${sender.alias} 的文本消息" else "已接收：$displayName")
            }
        }
    }

    private fun updateTaskStatus(key: String, status: TransferStatus, error: String? = null) {
        _state.update { st ->
            st.copy(tasks = st.tasks.map { t ->
                if (t.key != key) t else t.copy(
                    status = status,
                    transferred = if (status == TransferStatus.Completed) t.size else t.transferred,
                    speedBps = if (status == TransferStatus.Active) t.speedBps else 0L,
                    etaSeconds = if (status == TransferStatus.Completed) 0L else t.etaSeconds,
                    error = error,
                )
            })
        }
    }

    private fun updateTaskProgress(key: String, bytes: Long) {
        val tracker = trackers.getOrPut(key) { SpeedTracker() }
        _state.update { st ->
            st.copy(tasks = st.tasks.map { t ->
                if (t.key != key) t else {
                    val (bps, eta) = tracker.update(bytes, t.size)
                    t.copy(transferred = bytes, speedBps = bps, etaSeconds = eta)
                }
            })
        }
    }

    private fun appendHistory(item: TransferHistoryItem) {
        synchronized(historyLock) {
            val next = (listOf(item) + _state.value.history).take(MAX_HISTORY)
            platform.saveHistory(next)
            _state.update { it.copy(history = next) }
        }
    }

    private fun recordPeer(info: PeerInfo, address: String) {
        if (info.fingerprint == fingerprint || address.isBlank()) return
        val now = System.currentTimeMillis()
        peersMap[info.fingerprint] = PeerEntry(info, address, now, online = true)
        trimAndEmitPeers(now)
    }

    private fun refreshOnlineStatus() {
        val now = System.currentTimeMillis()
        for ((k, v) in peersMap) {
            val online = now - v.lastSeenMs <= PEER_TIMEOUT_MS
            if (online != v.online) peersMap[k] = v.copy(online = online)
        }
        trimAndEmitPeers(now)
    }

    private fun trimAndEmitPeers(now: Long) {
        val sorted = peersMap.values
            .map { it.copy(online = now - it.lastSeenMs <= PEER_TIMEOUT_MS) }
            .sortedWith(compareByDescending<PeerEntry> { it.online }.thenByDescending { it.lastSeenMs })
            .take(MAX_PEERS)
        _state.update { it.copy(peers = sorted) }
    }

    private fun taskKey(direction: TransferDirection, sessionId: String, fileId: String): String =
        "${direction.name}:$sessionId:$fileId"

    override fun close() {
        for (sid in outgoingControls.keys.toList()) cancelSession(sid)
        for (deferred in incomingDecisions.values) deferred.complete(false)
        incomingDecisions.clear()
        discovery?.close()
        discovery = null
        server?.close()
        server = null
        scope.cancel()
    }

    companion object {
        private const val PEER_TIMEOUT_MS = 90_000L
        private const val MAX_PEERS = 64
        private const val MAX_HISTORY = 200

        internal fun parseHostPort(raw: String): Pair<String, Int>? {
            val s = raw.trim().removePrefix("http://").removePrefix("https://").substringBefore('/')
            if (s.isEmpty()) return null
            if (s.startsWith('[')) {
                val close = s.indexOf(']')
                if (close < 0) return null
                val host = s.substring(1, close)
                val rest = s.substring(close + 1)
                val port = if (rest.startsWith(':')) rest.substring(1).toIntOrNull() else LOCALSEND_PORT
                if (port == null || port !in 1..65535 || host.isBlank()) return null
                return host to port
            }
            val colon = s.lastIndexOf(':')
            return if (colon > 0 && s.indexOf(':') == colon) {
                val host = s.substring(0, colon).trim()
                val port = s.substring(colon + 1).trim().toIntOrNull() ?: return null
                if (host.isBlank() || port !in 1..65535) null else host to port
            } else {
                s to LOCALSEND_PORT
            }
        }
    }
}
