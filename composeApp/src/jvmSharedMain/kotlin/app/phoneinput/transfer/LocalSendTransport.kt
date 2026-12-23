package app.phoneinput.transfer

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.*
import kotlin.concurrent.thread

private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

internal fun isAllowedLanAddress(address: InetAddress, extraAllowed: (InetAddress) -> Boolean = { false }): Boolean {
    if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
    if (address is Inet4Address) {
        val b = address.address
        val b0 = b[0].toInt() and 0xff
        val b1 = b[1].toInt() and 0xff
        // RFC 6598 (100.64.0.0/10)，常见于 Tailscale / 异地组网。
        if (b0 == 100 && b1 in 64..127) return true
    }
    return extraAllowed(address)
}

internal fun lanSslContext(expectedFingerprint: String? = null): SSLContext {
    val normalized = expectedFingerprint?.replace(":", "")?.trim()?.lowercase()?.takeIf { HEX_64.matches(it) }
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            if (normalized != null) {
                val cert = chain.firstOrNull() ?: throw javax.net.ssl.SSLPeerUnverifiedException("缺少证书")
                val actual = sha256Hex(cert.encoded)
                if (!actual.equals(normalized, ignoreCase = true)) {
                    throw javax.net.ssl.SSLPeerUnverifiedException("对端证书指纹不匹配")
                }
            }
        }
    }
    return SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(trust), SecureRandom())
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun hostHeader(address: String, port: Int): String =
    if (':' in address && !address.startsWith('[')) "[$address]:$port" else "$address:$port"

internal fun openPeerSocket(
    address: String,
    port: Int,
    protocol: String,
    fingerprint: String? = null,
    connectTimeoutMs: Int = 3_000,
    readTimeoutMs: Int = 30_000,
): Socket {
    val raw = Socket()
    try {
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(address, port), connectTimeoutMs)
        raw.soTimeout = readTimeoutMs
        if (protocol.equals("https", true)) {
            val ctx = lanSslContext(fingerprint)
            val ssl = ctx.socketFactory.createSocket(raw, address, port, true) as SSLSocket
            ssl.soTimeout = readTimeoutMs
            ssl.startHandshake()
            return ssl
        }
        return raw
    } catch (e: Exception) {
        runCatching { raw.close() }
        throw e
    }
}

internal fun sendRegister(
    address: String,
    port: Int,
    protocol: String,
    selfInfo: PeerInfo,
    expectedFingerprint: String? = null,
    connectTimeoutMs: Int = 800,
    readTimeoutMs: Int = 1_500,
): PeerInfo? = runCatching {
    openPeerSocket(address, port, protocol, expectedFingerprint, connectTimeoutMs, readTimeoutMs).use { socket ->
        val body = selfInfo.toJson().toString().encodeToByteArray()
        val out = socket.getOutputStream()
        out.writeHttpRequest("POST", REGISTER, hostHeader(address, port), body.size.toLong(), "application/json", close = true)
        out.write(body)
        out.flush()
        val input = socket.getInputStream()
        val head = input.httpHead(allowMissingLength = true, allowChunked = true)
        val status = head.line.split(' ').getOrNull(1)
        if (status != "200") return@use null
        val json = Json.parseToJsonElement(input.readBodyBytes(head, MAX_METADATA).decodeToString()).jsonObject
        PeerInfo.fromJson(json)
    }
}.getOrNull()

internal fun sendCancel(peer: PeerEntry, sessionId: String) {
    runCatching {
        openPeerSocket(peer.address, peer.port, peer.protocol, peer.info.fingerprint, 1_500, 2_000).use { socket ->
            val out = socket.getOutputStream()
            out.writeHttpRequest("POST", cancelRoute(sessionId), hostHeader(peer.address, peer.port), 0L, null, close = true)
            out.flush()
        }
    }
}

internal data class SendFileResult(
    val fileId: String,
    val status: TransferStatus,
    val error: String? = null,
)

/**
 * 复用 LocalSend.kt 协议头、路由与 JSON 编码完成标准 LocalSend v2 多文件/文本上传。
 */
internal fun sendLocalSendSession(
    peer: PeerEntry,
    selfInfo: PeerInfo,
    files: List<TransferFileMeta>,
    openStream: (String) -> InputStream,
    isCancelled: () -> Boolean,
    onSessionCreated: (String) -> Unit = {},
    onSocketChanged: (Socket?) -> Unit = {},
    onFileStatus: (String, TransferStatus, String?) -> Unit = { _, _, _ -> },
    onFileProgress: (String, Long) -> Unit = { _, _ -> },
): List<SendFileResult> {
    require(files.isNotEmpty())
    val body = buildJsonObject {
        put("info", selfInfo.toJson())
        putJsonObject("files") { files.forEach { put(it.id, it.toJson()) } }
    }.toString().encodeToByteArray()

    // 第一阶段：prepare-upload，等待对端点击确认（最多 120 秒）。
    val prepareSocket = openPeerSocket(peer.address, peer.port, peer.protocol, peer.info.fingerprint, 5_000, 120_000)
    onSocketChanged(prepareSocket)
    val (sessionId, tokenMap) = try {
        prepareSocket.use { socket ->
            val out = socket.getOutputStream()
            out.writeHttpRequest("POST", PREPARE, hostHeader(peer.address, peer.port), body.size.toLong(), "application/json", close = true)
            out.write(body)
            out.flush()
            val input = socket.getInputStream()
            var head = input.httpHead(allowMissingLength = true, allowChunked = true)
            if (head.line.split(' ').getOrNull(1) == "100") {
                head = input.httpHead(allowMissingLength = true, allowChunked = true)
            }
            val status = head.line.split(' ').getOrNull(1)
            when (status) {
                "200" -> {
                    val raw = input.readBodyBytes(head, MAX_METADATA)
                    val obj = Json.parseToJsonElement(raw.decodeToString(throwOnInvalidSequence = true)).jsonObject
                    val sid = obj["sessionId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: throw IOException("对端未返回 sessionId")
                    val tokens = obj["files"]?.jsonObject?.entries?.mapNotNull { (k, v) ->
                        v.jsonPrimitive.contentOrNull?.let { k to it }
                    }?.toMap().orEmpty()
                    sid to tokens
                }
                "204" -> return files.map {
                    onFileStatus(it.id, TransferStatus.Completed, null)
                    SendFileResult(it.id, TransferStatus.Completed)
                }
                "403" -> {
                    val msg = if (isCancelled()) "已取消" else "对方拒绝接收"
                    val st = if (isCancelled()) TransferStatus.Cancelled else TransferStatus.Rejected
                    return files.map {
                        onFileStatus(it.id, st, msg)
                        SendFileResult(it.id, st, msg)
                    }
                }
                "401" -> throw IOException("对方开启了 PIN 校验，暂不支持免密发送")
                "409" -> throw IOException("对方正在处理另一个接收会话，请稍后再试")
                "507" -> throw IOException("对方存储空间不足")
                "400" -> throw IOException("对方无法接收所选文件名或大小")
                else -> throw IOException("发送请求失败（HTTP ${status ?: "?"}）")
            }
        }
    } finally {
        onSocketChanged(null)
    }

    onSessionCreated(sessionId)
    val results = ArrayList<SendFileResult>(files.size)
    val buffer = ByteArray(TRANSFER_CHUNK_BYTES)

    // 第二阶段：逐个文件上传。
    for (file in files) {
        if (isCancelled()) {
            onFileStatus(file.id, TransferStatus.Cancelled, "已取消")
            results += SendFileResult(file.id, TransferStatus.Cancelled, "已取消")
            continue
        }
        val token = tokenMap[file.id]
        if (token.isNullOrBlank()) {
            onFileStatus(file.id, TransferStatus.Rejected, "对方未接收此文件")
            results += SendFileResult(file.id, TransferStatus.Rejected, "对方未接收此文件")
            continue
        }
        onFileStatus(file.id, TransferStatus.Active, null)
        var uploadSocket: Socket? = null
        try {
            uploadSocket = openPeerSocket(peer.address, peer.port, peer.protocol, peer.info.fingerprint, 5_000, 30_000)
            onSocketChanged(uploadSocket)
            uploadSocket.use { socket ->
                val out = socket.getOutputStream()
                val route = uploadRoute(sessionId, file.id, token)
                out.writeHttpRequest("POST", route, hostHeader(peer.address, peer.port), file.size, file.fileType, close = true)
                openStream(file.id).use { source ->
                    var count = 0L
                    while (count < file.size) {
                        if (isCancelled()) throw InterruptedIOException("已取消")
                        val n = source.read(buffer, 0, minOf(buffer.size.toLong(), file.size - count).toInt())
                        if (n < 0) throw EOFException("源文件已变化，请重新选择")
                        out.write(buffer, 0, n)
                        count += n
                        onFileProgress(file.id, count)
                    }
                }
                out.flush()
                if (isCancelled()) throw InterruptedIOException("已取消")
                val head = socket.getInputStream().httpHead(allowMissingLength = true, allowChunked = true)
                val status = head.line.split(' ').getOrNull(1)
                if (status != "200") {
                    if (isCancelled()) throw InterruptedIOException("已取消")
                    throw IOException(when (status) {
                        "403" -> "上传被对方拒绝或已取消"
                        "422" -> "文件校验不一致（SHA-256）"
                        "507" -> "对方存储空间不足"
                        else -> "上传失败（HTTP ${status ?: "?"}）"
                    })
                }
            }
            onFileStatus(file.id, TransferStatus.Completed, null)
            results += SendFileResult(file.id, TransferStatus.Completed)
        } catch (e: Exception) {
            val st = if (isCancelled() || e is InterruptedIOException) TransferStatus.Cancelled else TransferStatus.Failed
            val msg = if (st == TransferStatus.Cancelled) "已取消" else (e.message ?: "网络中断")
            onFileStatus(file.id, st, msg)
            results += SendFileResult(file.id, st, msg)
        } finally {
            onSocketChanged(null)
            runCatching { uploadSocket?.close() }
        }
    }
    return results
}

/**
 * 标准 LocalSend v2 HTTP 服务端（局域网默认端口 53317，端口被占时自动回退备用端口）。
 */
internal class LocalSendServer(
    private val preferredPort: Int = LOCALSEND_PORT,
    private val selfInfo: () -> PeerInfo,
    private val autoAccept: () -> Boolean,
    private val isExtraAllowedPeer: (InetAddress) -> Boolean = { false },
    private val hasSpaceFor: (Long) -> Boolean,
    private val prepareWriter: (relativePath: String, size: Long, mimeType: String) -> IncomingWriter,
    private val onPeerSeen: (PeerInfo, String) -> Unit,
    private val onOfferAwaitDecision: (IncomingOffer) -> CompletableDeferred<Boolean>,
    private val onOfferDismissed: (String) -> Unit,
    private val onFileStatus: (sessionId: String, file: TransferFileMeta, sender: PeerInfo, status: TransferStatus, savedLocation: String?, textContent: String?, error: String?) -> Unit,
    private val onFileProgress: (sessionId: String, fileId: String, transferred: Long) -> Unit,
    private val logWarn: (String, Throwable?) -> Unit = { _, _ -> },
) : Closeable {
    private class ActiveIncomingSession(
        val sessionId: String,
        val sender: PeerInfo,
        val files: Map<String, TransferFileMeta>,
        val tokens: Map<String, String>,
    ) {
        val cancelled = AtomicBoolean(false)
        val accepted = AtomicBoolean(false)
        val activeSockets = CopyOnWriteArrayList<Socket>()
        val completed = ConcurrentHashMap.newKeySet<String>()
        var decision: CompletableDeferred<Boolean>? = null
    }

    private val sessions = ConcurrentHashMap<String, ActiveIncomingSession>()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var closed = false
    @Volatile var boundPort: Int = 0
        private set
    val isRunning: Boolean get() = serverSocket != null && !closed

    fun bindAndStart(): Int {
        val s = ServerSocket()
        s.reuseAddress = true
        val chosen = if (preferredPort == 0) {
            s.bind(InetSocketAddress(0))
            s.localPort
        } else {
            var bound: Int? = null
            for (candidate in (preferredPort..(preferredPort + 10))) {
                try {
                    s.bind(InetSocketAddress(candidate))
                    bound = candidate
                    break
                } catch (_: BindException) {
                    continue
                }
            }
            bound ?: run {
                s.bind(InetSocketAddress(0))
                s.localPort
            }
        }
        boundPort = chosen
        serverSocket = s
        thread(name = "ls-http-accept", isDaemon = true) {
            while (!closed) {
                val client = try {
                    s.accept()
                } catch (_: IOException) {
                    break
                }
                if (!isAllowedLanAddress(client.inetAddress, isExtraAllowedPeer)) {
                    runCatching { client.close() }
                    continue
                }
                thread(name = "ls-http-conn", isDaemon = true) { handleClient(client) }
            }
        }
        return chosen
    }

    fun cancelSession(sessionId: String) {
        val session = sessions[sessionId] ?: return
        if (!session.cancelled.compareAndSet(false, true)) return
        session.decision?.complete(false)
        onOfferDismissed(sessionId)
        for (sock in session.activeSockets) runCatching { sock.close() }
        for ((id, meta) in session.files) {
            if (id !in session.completed) {
                onFileStatus(sessionId, meta, session.sender, TransferStatus.Cancelled, null, null, "已取消")
            }
        }
        sessions.remove(sessionId)
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.tcpNoDelay = true
                sock.soTimeout = 30_000
                val input = sock.getInputStream()
                val output = sock.getOutputStream()
                val head = input.httpHead(allowMissingLength = true, allowChunked = true)
                val parts = head.line.split(' ')
                if (parts.size < 2) return output.writeHttpReply("400 Bad Request", close = true)
                val method = parts[0].uppercase()
                val (path, query) = parseQuery(parts[1])
                val remoteIp = sock.inetAddress.hostAddress.orEmpty()

                if (head.expectContinue) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".encodeToByteArray())
                    output.flush()
                }

                when {
                    method == "OPTIONS" -> output.writeHttpReply("204 No Content", close = true)
                    method == "GET" && path == INFO -> {
                        output.writeHttpReply("200 OK", selfInfo().toJson().toString(), close = true)
                    }
                    method == "POST" && path == REGISTER -> {
                        val raw = input.readBodyBytes(head, MAX_METADATA)
                        val json = Json.parseToJsonElement(raw.decodeToString(throwOnInvalidSequence = true)).jsonObject
                        val peer = PeerInfo.fromJson(json) ?: return output.writeHttpReply("400 Bad Request", close = true)
                        if (peer.fingerprint != selfInfo().fingerprint) onPeerSeen(peer, remoteIp)
                        output.writeHttpReply("200 OK", selfInfo().toJson().toString(), close = true)
                    }
                    method == "POST" && path == PREPARE -> handlePrepare(sock, input, output, head, remoteIp)
                    method == "POST" && path == UPLOAD -> handleUpload(sock, input, output, head, query)
                    method == "POST" && path == CANCEL -> {
                        val sid = query["sessionId"]
                        if (!sid.isNullOrBlank()) cancelSession(sid)
                        output.writeHttpReply("200 OK", close = true)
                    }
                    else -> output.writeHttpReply("404 Not Found", close = true)
                }
            } catch (_: IllegalArgumentException) {
                runCatching { sock.getOutputStream().writeHttpReply("400 Bad Request", close = true) }
            } catch (_: IOException) {
                // 对端断开或本机取消，忽略噪声。
            } catch (e: Exception) {
                logWarn("LocalSend 请求处理异常: ${e.message}", e)
                runCatching { sock.getOutputStream().writeHttpReply("500 Internal Server Error", close = true) }
            }
        }
    }

    private fun handlePrepare(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        head: HttpHead,
        remoteIp: String,
    ) {
        val raw = input.readBodyBytes(head, MAX_METADATA)
        val obj = Json.parseToJsonElement(raw.decodeToString(throwOnInvalidSequence = true)).jsonObject
        val sender = obj["info"]?.jsonObject?.let(PeerInfo::fromJson)
            ?: return output.writeHttpReply("400 Bad Request", close = true)
        if (sender.fingerprint != selfInfo().fingerprint) onPeerSeen(sender, remoteIp)
        val filesObj = obj["files"]?.jsonObject ?: return output.writeHttpReply("400 Bad Request", close = true)
        if (filesObj.isEmpty()) return output.writeHttpReply("204 No Content", close = true)
        val files = LinkedHashMap<String, TransferFileMeta>()
        for ((key, value) in filesObj) {
            val meta = TransferFileMeta.fromJson(key, value.jsonObject)
                ?: return output.writeHttpReply("400 Bad Request", close = true)
            files[key] = meta
        }
        val diskBytes = files.values.filterNot { it.isTextMessage }.sumOf { it.size }
        if (diskBytes > 0L && !hasSpaceFor(diskBytes)) {
            return output.writeHttpReply("507 Insufficient Storage", close = true)
        }
        val sessionId = UUID.randomUUID().toString()
        val tokens = files.keys.associateWith { UUID.randomUUID().toString() }
        val session = ActiveIncomingSession(sessionId, sender, files, tokens)
        session.activeSockets += socket
        sessions[sessionId] = session

        val accepted = if (autoAccept()) {
            true
        } else {
            socket.soTimeout = 120_000
            val offer = IncomingOffer(sessionId, sender, remoteIp, files.values.toList())
            val deferred = onOfferAwaitDecision(offer)
            session.decision = deferred
            try {
                runBlocking { withTimeoutOrNull(115_000L) { deferred.await() } } ?: false
            } finally {
                onOfferDismissed(sessionId)
            }
        }
        session.activeSockets.remove(socket)

        if (!accepted || session.cancelled.get()) {
            if (!session.cancelled.get()) {
                for (meta in files.values) {
                    onFileStatus(sessionId, meta, sender, TransferStatus.Rejected, null, null, "已拒绝接收")
                }
            }
            sessions.remove(sessionId)
            return output.writeHttpReply("403 Forbidden", close = true)
        }
        session.accepted.set(true)
        for (meta in files.values) {
            onFileStatus(sessionId, meta, sender, TransferStatus.Waiting, null, null, null)
        }
        val reply = buildJsonObject {
            put("sessionId", sessionId)
            putJsonObject("files") { tokens.forEach { (k, v) -> put(k, v) } }
        }.toString()
        output.writeHttpReply("200 OK", reply, close = true)
    }

    private fun handleUpload(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        head: HttpHead,
        query: Map<String, String>,
    ) {
        val sid = query["sessionId"] ?: return output.writeHttpReply("403 Forbidden", close = true)
        val fid = query["fileId"] ?: return output.writeHttpReply("403 Forbidden", close = true)
        val token = query["token"] ?: return output.writeHttpReply("403 Forbidden", close = true)
        val session = sessions[sid] ?: return output.writeHttpReply("403 Forbidden", close = true)
        if (session.cancelled.get() || !session.accepted.get() || session.tokens[fid] != token) {
            return output.writeHttpReply("403 Forbidden", close = true)
        }
        val meta = session.files[fid] ?: return output.writeHttpReply("400 Bad Request", close = true)
        if (!head.chunked && head.size != meta.size) {
            return output.writeHttpReply("400 Bad Request", close = true)
        }
        session.activeSockets += socket
        onFileStatus(sid, meta, session.sender, TransferStatus.Active, null, null, null)
        val digest = meta.sha256?.takeIf { HEX_64.matches(it) }?.let { MessageDigest.getInstance("SHA-256") }

        try {
            if (meta.isTextMessage) {
                val out = ByteArrayOutputStream(minOf(meta.size.toInt().coerceAtLeast(16), MAX_TEXT_MESSAGE_BYTES))
                var received = 0L
                val writeBytes: (ByteArray, Int) -> Unit = { buf, len ->
                    if (session.cancelled.get()) throw InterruptedIOException("已取消")
                    out.write(buf, 0, len)
                    digest?.update(buf, 0, len)
                    received += len
                    onFileProgress(sid, fid, received)
                }
                if (head.chunked) {
                    input.readChunkedTo(MAX_TEXT_MESSAGE_BYTES.toLong(), writeBytes)
                } else {
                    streamFixedLength(input, meta.size, session.cancelled, writeBytes)
                }
                if (session.cancelled.get()) throw InterruptedIOException("已取消")
                if (!verifyDigest(digest, meta.sha256)) {
                    onFileStatus(sid, meta, session.sender, TransferStatus.Failed, null, null, "SHA-256 校验失败")
                    return output.writeHttpReply("422 Unprocessable Entity", close = true)
                }
                val text = out.toByteArray().decodeToString(throwOnInvalidSequence = true)
                session.completed += fid
                onFileStatus(sid, meta, session.sender, TransferStatus.Completed, null, text, null)
                output.writeHttpReply("200 OK", close = true)
            } else {
                val writer = prepareWriter(meta.fileName, meta.size, meta.fileType)
                var committed = false
                try {
                    var received = 0L
                    val writeBytes: (ByteArray, Int) -> Unit = { buf, len ->
                        if (session.cancelled.get()) throw InterruptedIOException("已取消")
                        writer.output.write(buf, 0, len)
                        digest?.update(buf, 0, len)
                        received += len
                        onFileProgress(sid, fid, received)
                    }
                    if (head.chunked) {
                        input.readChunkedTo(-1L, writeBytes)
                    } else {
                        streamFixedLength(input, meta.size, session.cancelled, writeBytes)
                    }
                    if (session.cancelled.get()) throw InterruptedIOException("已取消")
                    if (!verifyDigest(digest, meta.sha256)) {
                        writer.abort()
                        onFileStatus(sid, meta, session.sender, TransferStatus.Failed, null, null, "SHA-256 校验失败")
                        return output.writeHttpReply("422 Unprocessable Entity", close = true)
                    }
                    val location = writer.commit()
                    committed = true
                    session.completed += fid
                    onFileStatus(sid, meta, session.sender, TransferStatus.Completed, location, null, null)
                    output.writeHttpReply("200 OK", close = true)
                } finally {
                    if (!committed) runCatching { writer.abort() }
                }
            }
        } catch (e: Exception) {
            if (session.cancelled.get() || e is InterruptedIOException) {
                onFileStatus(sid, meta, session.sender, TransferStatus.Cancelled, null, null, "已取消")
                runCatching { output.writeHttpReply("403 Forbidden", close = true) }
            } else {
                onFileStatus(sid, meta, session.sender, TransferStatus.Failed, null, null, e.message ?: "接收失败")
                runCatching { output.writeHttpReply("500 Internal Server Error", close = true) }
            }
        } finally {
            session.activeSockets.remove(socket)
            if (session.completed.size >= session.files.size) {
                sessions.remove(sid)
            }
        }
    }

    private fun streamFixedLength(
        input: InputStream,
        expectedSize: Long,
        cancelled: AtomicBoolean,
        onData: (ByteArray, Int) -> Unit,
    ) {
        val buffer = ByteArray(TRANSFER_CHUNK_BYTES)
        var remaining = expectedSize
        while (remaining > 0L) {
            if (cancelled.get()) throw InterruptedIOException("已取消")
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("传输提前中断")
            onData(buffer, n)
            remaining -= n
        }
    }

    private fun verifyDigest(digest: MessageDigest?, expected: String?): Boolean {
        if (digest == null || expected == null) return true
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        return actual.equals(expected, ignoreCase = true)
    }

    override fun close() {
        closed = true
        for (sid in sessions.keys.toList()) cancelSession(sid)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }
}

/**
 * LocalSend v2 局域网发现：UDP 组播（224.0.0.167:53317）+ /24 网段 HTTP /register 兜底扫描。
 */
internal class LocalSendDiscovery(
    private val selfInfo: () -> PeerInfo,
    private val lanAddresses: () -> List<String>,
    private val extraProbeAddresses: () -> List<String>,
    private val onPeerSeen: (PeerInfo, String) -> Unit,
    private val onScanningChanged: (Boolean) -> Unit,
    private val acquireMulticastLock: () -> Unit = {},
    private val releaseMulticastLock: () -> Unit = {},
    private val logWarn: (String, Throwable?) -> Unit = { _, _ -> },
) : Closeable {
    private val group: InetAddress = InetAddress.getByName(MULTICAST_GROUP)
    @Volatile private var multicastSocket: MulticastSocket? = null
    @Volatile private var closed = false
    private val lastReplyAt = ConcurrentHashMap<String, Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var scanJob: Job? = null

    fun start() {
        acquireMulticastLock()
        try {
            val socket = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(LOCALSEND_PORT))
                timeToLive = 4
            }
            joinAllInterfaces(socket)
            multicastSocket = socket
            thread(name = "ls-multicast-rx", isDaemon = true) { listenLoop(socket) }
        } catch (e: Exception) {
            logWarn("LocalSend 组播监听启动失败，改用主动扫描: ${e.message}", e)
        }
        refresh(scanSubnet = true)
        scope.launch {
            while (isActive && !closed) {
                delay(30_000L)
                sendMulticastPacket(announce = true)
            }
        }
    }

    fun refresh(scanSubnet: Boolean = true) {
        if (closed) return
        scope.launch {
            repeat(3) { idx ->
                sendMulticastPacket(announce = true)
                if (idx < 2) delay(if (idx == 0) 350L else 900L)
            }
        }
        if (!scanSubnet) return
        scanJob?.cancel()
        scanJob = scope.launch {
            onScanningChanged(true)
            try {
                probeKnownAndSubnets()
            } finally {
                onScanningChanged(false)
            }
        }
    }

    private fun joinAllInterfaces(socket: MulticastSocket) {
        val groupSockAddr = InetSocketAddress(group, LOCALSEND_PORT)
        runCatching {
            val nics = NetworkInterface.getNetworkInterfaces() ?: return
            for (nic in nics.asSequence()) {
                if (!nic.isUp || nic.isLoopback || !nic.supportsMulticast()) continue
                if (nic.inetAddresses.asSequence().none { it is Inet4Address }) continue
                runCatching { socket.joinGroup(groupSockAddr, nic) }
            }
        }.onFailure {
            @Suppress("DEPRECATION")
            runCatching { socket.joinGroup(group) }
        }
    }

    private fun listenLoop(socket: MulticastSocket) {
        val buf = ByteArray(8192)
        while (!closed && !socket.isClosed) {
            try {
                val dp = DatagramPacket(buf, buf.size)
                socket.receive(dp)
                val ip = dp.address?.hostAddress ?: continue
                val text = String(dp.data, dp.offset, dp.length, Charsets.UTF_8)
                val obj = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: continue
                val peer = PeerInfo.fromJson(obj) ?: continue
                val me = selfInfo()
                if (peer.fingerprint == me.fingerprint) continue
                onPeerSeen(peer, ip)
                val shouldReply = obj["announce"]?.jsonPrimitive?.booleanOrNull == true ||
                    obj["announcement"]?.jsonPrimitive?.booleanOrNull == true
                if (shouldReply) {
                    val now = System.currentTimeMillis()
                    val prev = lastReplyAt[ip] ?: 0L
                    if (now - prev >= 1_500L) {
                        lastReplyAt[ip] = now
                        scope.launch {
                            val replied = sendRegister(
                                ip, peer.port, peer.protocol, selfInfo(), peer.fingerprint,
                                connectTimeoutMs = 1_200, readTimeoutMs = 1_500,
                            )
                            if (replied == null) sendUdpReply(dp.address, LOCALSEND_PORT)
                        }
                    }
                }
            } catch (_: IOException) {
                if (closed || socket.isClosed) break
            } catch (_: Exception) {
                // 忽略异常格式数据包。
            }
        }
    }

    private fun sendMulticastPacket(announce: Boolean) {
        val bytes = selfInfo().toJson(announce = announce).toString().encodeToByteArray()
        val socket = multicastSocket
        if (socket != null && !socket.isClosed) {
            val nics = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
                .filter { it.isUp && !it.isLoopback && it.supportsMulticast() && it.inetAddresses.asSequence().any { a -> a is Inet4Address } }
            if (nics.isNotEmpty()) {
                for (nic in nics) {
                    runCatching {
                        MulticastSocket().use { sender ->
                            sender.networkInterface = nic
                            sender.timeToLive = 4
                            sender.send(DatagramPacket(bytes, bytes.size, group, LOCALSEND_PORT))
                        }
                    }
                }
            }
            runCatching { socket.send(DatagramPacket(bytes, bytes.size, group, LOCALSEND_PORT)) }
        } else {
            runCatching {
                DatagramSocket().use { sender ->
                    sender.send(DatagramPacket(bytes, bytes.size, group, LOCALSEND_PORT))
                }
            }
        }
    }

    private fun sendUdpReply(target: InetAddress, port: Int) {
        val bytes = selfInfo().toJson(announce = false).toString().encodeToByteArray()
        runCatching {
            val s = multicastSocket
            if (s != null && !s.isClosed) s.send(DatagramPacket(bytes, bytes.size, target, port))
            else DatagramSocket().use { it.send(DatagramPacket(bytes, bytes.size, target, port)) }
        }
    }

    private suspend fun probeKnownAndSubnets() = coroutineScope {
        val me = selfInfo()
        val ownIps = lanAddresses().toSet()
        val extra = extraProbeAddresses().filter { it.isNotBlank() && it !in ownIps }.distinct()
        val semaphore = Semaphore(24)

        val candidates = LinkedHashSet<String>()
        candidates += extra
        // 最多扫 3 个本地 /24 网段，避免多虚拟网卡下耗时过久。
        val prefixes = ownIps.mapNotNull { ip ->
            val parts = ip.split('.')
            if (parts.size == 4 && parts[0].toIntOrNull() != 127) "${parts[0]}.${parts[1]}.${parts[2]}." else null
        }.distinct().take(3)
        for (prefix in prefixes) {
            for (host in 1..254) {
                val ip = "$prefix$host"
                if (ip !in ownIps) candidates += ip
            }
        }

        val jobs = candidates.map { ip ->
            launch(Dispatchers.IO) {
                semaphore.acquire()
                try {
                    if (!isActive || closed) return@launch
                    val reply = sendRegister(
                        ip, LOCALSEND_PORT, "http", me,
                        connectTimeoutMs = 350, readTimeoutMs = 900,
                    )
                    if (reply != null && reply.fingerprint != me.fingerprint) {
                        onPeerSeen(reply, ip)
                    }
                } finally {
                    semaphore.release()
                }
            }
        }
        jobs.joinAll()
    }

    override fun close() {
        closed = true
        scanJob?.cancel()
        scope.cancel()
        runCatching { multicastSocket?.close() }
        multicastSocket = null
        releaseMulticastLock()
    }
}
