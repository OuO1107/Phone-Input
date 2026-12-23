package app.phoneinput.transfer

import app.phoneinput.protocol.ScreenWire
import app.phoneinput.secure.SecureChannel
import kotlinx.serialization.json.*
import java.io.*
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPair
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID

// LocalSend v2 协议常量与公共 HTTP/JSON 工具（同时服务于加密隧道附件上传与局域网双向互传）。
internal const val API = "/api/localsend/v2"
internal const val INFO = "$API/info"
internal const val REGISTER = "$API/register"
internal const val PREPARE = "$API/prepare-upload"
internal const val UPLOAD = "$API/upload"
internal const val CANCEL = "$API/cancel"
internal const val MULTICAST_GROUP = "224.0.0.167"
internal const val LOCALSEND_PORT = 53317
internal const val PROTOCOL_VERSION = "2.1"
internal const val MAX_METADATA = 65536
internal const val MAX_TEXT_MESSAGE_BYTES = 2 * 1024 * 1024
internal const val ATTACHMENT = 80
internal const val PATH_HEADER = "X-PhoneInput-Path"
internal const val TRANSFER_CHUNK_BYTES = 128 * 1024

internal data class HttpHead(
    val line: String,
    val size: Long,
    val path: String?,
    val chunked: Boolean = false,
    val contentType: String? = null,
    val expectContinue: Boolean = false,
)

internal fun InputStream.httpHead(): HttpHead = httpHead(allowMissingLength = false, allowChunked = false)

internal fun InputStream.httpHead(allowMissingLength: Boolean, allowChunked: Boolean): HttpHead {
    val buf = ByteArrayOutputStream()
    var last = 0
    while (last != 0x0d0a0d0a) {
        require(buf.size() < 16384)
        val b = read()
        if (b < 0) throw EOFException("连接已关闭，请确认对方仍在线")
        buf.write(b)
        last = (last shl 8) or b
    }
    val lines = buf.toString("US-ASCII").split("\r\n")
    var size: Long? = null
    var path: String? = null
    var chunked = false
    var contentType: String? = null
    var expectContinue = false
    for (line in lines.drop(1)) {
        if (line.isEmpty()) continue
        val name = line.substringBefore(':')
        val value = line.substringAfter(':').trim()
        when {
            name.equals("Content-Length", true) -> {
                require(size == null)
                size = value.toLong().also { require(it >= 0) }
            }
            name.equals("Transfer-Encoding", true) -> {
                require(allowChunked && value.equals("chunked", true))
                chunked = true
            }
            name.equals("Content-Type", true) -> contentType = value
            name.equals("Expect", true) && value.equals("100-continue", true) -> expectContinue = true
            name.equals(PATH_HEADER, true) -> path = Base64.getDecoder().decode(value).decodeToString()
        }
    }
    val resolvedSize = when {
        chunked -> -1L
        size != null -> size
        allowMissingLength -> 0L
        else -> requireNotNull(size)
    }
    return HttpHead(lines.first(), resolvedSize, path, chunked, contentType, expectContinue)
}

internal fun InputStream.metadata(size: Long): JsonObject {
    require(size in 1L..MAX_METADATA.toLong())
    val data = ByteArray(size.toInt())
    DataInputStream(this).readFully(data)
    return Json.parseToJsonElement(data.decodeToString(throwOnInvalidSequence = true)).jsonObject
}

internal fun InputStream.readBodyBytes(head: HttpHead, maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    if (head.chunked) {
        readChunkedTo(maxBytes.toLong()) { buf, len -> out.write(buf, 0, len) }
    } else {
        require(head.size in 0L..maxBytes.toLong())
        val buffer = ByteArray(minOf(maxBytes, 16384).coerceAtLeast(1))
        var remaining = head.size
        while (remaining > 0) {
            val n = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("请求体已中断")
            out.write(buffer, 0, n)
            remaining -= n
        }
    }
    return out.toByteArray()
}

internal fun InputStream.readChunkedTo(maxBytes: Long, onData: (ByteArray, Int) -> Unit): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val sizeLine = readAsciiLine() ?: throw EOFException("分块传输提前结束")
        val chunkSize = sizeLine.substringBefore(';').trim().toLongOrNull(16)
            ?: throw IllegalArgumentException("无效分块大小")
        require(chunkSize >= 0)
        if (chunkSize == 0L) {
            // 读取可选 trailer 头直到空行。
            while (true) {
                val trailer = readAsciiLine() ?: break
                if (trailer.isEmpty()) break
            }
            return total
        }
        require(maxBytes < 0 || total + chunkSize <= maxBytes) { "传输内容超过限制" }
        var remaining = chunkSize
        while (remaining > 0) {
            val n = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("分块传输提前结束")
            onData(buffer, n)
            total += n
            remaining -= n
        }
        val cr = read()
        val lf = read()
        require(cr == '\r'.code && lf == '\n'.code) { "分块结束符无效" }
    }
}

private fun InputStream.readAsciiLine(): String? {
    val buf = ByteArrayOutputStream()
    while (true) {
        val b = read()
        if (b < 0) return if (buf.size() == 0) null else buf.toString("US-ASCII")
        if (b == '\n'.code) {
            val raw = buf.toByteArray()
            val end = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
            return String(raw, 0, end, Charsets.US_ASCII)
        }
        require(buf.size() < 4096)
        buf.write(b)
    }
}

internal fun urlEncode(text: String): String = URLEncoder.encode(text, "UTF-8")

internal fun urlDecode(text: String): String = URLDecoder.decode(text, "UTF-8")

internal fun uploadRoute(session: String, id: String, token: String): String {
    return "$UPLOAD?sessionId=${urlEncode(session)}&fileId=${urlEncode(id)}&token=${urlEncode(token)}"
}

internal fun cancelRoute(session: String): String = "$CANCEL?sessionId=${urlEncode(session)}"

internal fun parseQuery(target: String): Pair<String, Map<String, String>> {
    val qIndex = target.indexOf('?')
    val path = (if (qIndex >= 0) target.substring(0, qIndex) else target).trimEnd('/').ifEmpty { "/" }
    if (qIndex < 0) return path to emptyMap()
    val params = LinkedHashMap<String, String>()
    for (pair in target.substring(qIndex + 1).split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        val k = runCatching { urlDecode(if (eq >= 0) pair.substring(0, eq) else pair) }.getOrNull() ?: continue
        val v = runCatching { urlDecode(if (eq >= 0) pair.substring(eq + 1) else "") }.getOrNull() ?: continue
        params[k] = v
    }
    return path to params
}

internal fun OutputStream.writeHttpRequest(
    method: String,
    route: String,
    host: String,
    size: Long,
    type: String? = null,
    close: Boolean = false,
) {
    val sb = StringBuilder()
    sb.append(method).append(' ').append(route).append(" HTTP/1.1\r\n")
    sb.append("Host: ").append(host).append("\r\n")
    if (type != null) sb.append("Content-Type: ").append(type).append("\r\n")
    sb.append("Content-Length: ").append(size).append("\r\n")
    if (close) sb.append("Connection: close\r\n")
    sb.append("\r\n")
    write(sb.toString().encodeToByteArray())
}

internal fun OutputStream.writeHttpReply(
    status: String,
    json: String = "",
    extraHeaders: Map<String, String> = emptyMap(),
    close: Boolean = false,
) {
    val body = json.encodeToByteArray()
    val sb = StringBuilder()
    sb.append("HTTP/1.1 ").append(status).append("\r\n")
    sb.append("Content-Length: ").append(body.size).append("\r\n")
    if (body.isNotEmpty()) sb.append("Content-Type: application/json; charset=utf-8\r\n")
    else sb.append("Content-Type: application/json\r\n")
    for ((k, v) in extraHeaders) sb.append(k).append(": ").append(v).append("\r\n")
    if (close) sb.append("Connection: close\r\n")
    sb.append("\r\n")
    write(sb.toString().encodeToByteArray())
    if (body.isNotEmpty()) write(body)
    flush()
}

private val reservedNames = Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])")

internal fun validFileName(name: String): Boolean = name.isNotBlank() && name.length <= 255 &&
    name != "." && name != ".." &&
    name.none { it < ' ' || it in "<>:\"/\\|?*" } && name.last() !in " ." &&
    !reservedNames.matches(name.substringBefore('.').trimEnd())

/** 校验文件夹传输的相对路径（以 `/` 分隔，禁止穿越、盘符、反斜杠与保留名）。 */
internal fun safeRelativePath(raw: String): List<String>? {
    if (raw.isBlank() || raw.length > 1024 || raw.startsWith('/') || raw.contains('\\')) return null
    val segments = raw.split('/')
    if (segments.isEmpty() || segments.size > 16) return null
    if (segments.any { !validFileName(it) }) return null
    return segments
}

private fun OutputStream.post(route: String, size: Long, type: String) {
    writeHttpRequest("POST", route, "localhost", size, type, close = false)
}

private fun InputStream.response(): HttpHead {
    val head = httpHead()
    val status = head.line.split(' ').getOrNull(1)
    if (status != "200") throw IOException(when (status) {
        "403" -> "请先在电脑端允许这台手机控制"
        "400" -> "电脑无法接收这个文件名或大小"
        "507" -> "电脑下载目录空间不足"
        else -> "电脑接收失败（$status）"
    })
    return head
}

internal data class Attachment(val name: String, val size: Long, val type: String)

internal data class PeerInfo(
    val alias: String,
    val version: String = PROTOCOL_VERSION,
    val deviceModel: String = "",
    val deviceType: String = "desktop",
    val fingerprint: String,
    val port: Int = LOCALSEND_PORT,
    val protocol: String = "http",
    val download: Boolean = false,
) {
    fun toJson(announce: Boolean? = null): JsonObject = buildJsonObject {
        put("alias", alias)
        put("version", version)
        if (deviceModel.isNotBlank()) put("deviceModel", deviceModel)
        put("deviceType", deviceType)
        put("fingerprint", fingerprint)
        put("port", port)
        put("protocol", protocol)
        put("download", download)
        if (announce != null) put("announce", announce)
    }

    companion object {
        fun fromJson(obj: JsonObject): PeerInfo? {
            val alias = obj["alias"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val fingerprint = obj["fingerprint"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val port = obj["port"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..65535 } ?: LOCALSEND_PORT
            val protocol = obj["protocol"]?.jsonPrimitive?.contentOrNull?.lowercase()?.takeIf { it == "http" || it == "https" } ?: "http"
            val version = obj["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: PROTOCOL_VERSION
            val deviceModel = obj["deviceModel"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val deviceType = obj["deviceType"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty().ifBlank { "desktop" }
            val download = obj["download"]?.jsonPrimitive?.booleanOrNull ?: false
            return PeerInfo(alias, version, deviceModel, deviceType, fingerprint, port, protocol, download)
        }
    }
}

internal data class TransferFileMeta(
    val id: String,
    val fileName: String,
    val size: Long,
    val fileType: String = "application/octet-stream",
    val sha256: String? = null,
    val preview: String? = null,
) {
    val isTextMessage: Boolean
        get() = preview != null && fileType.startsWith("text/", ignoreCase = true) && size <= MAX_TEXT_MESSAGE_BYTES

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("fileName", fileName)
        put("size", size)
        put("fileType", fileType)
        if (!sha256.isNullOrBlank()) put("sha256", sha256)
        if (preview != null) put("preview", preview)
    }

    companion object {
        fun fromJson(key: String, obj: JsonObject): TransferFileMeta? {
            if (key.isEmpty() || key.length > 128) return null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: key
            if (id != key) return null
            val fileName = obj["fileName"]?.jsonPrimitive?.contentOrNull ?: return null
            if (safeRelativePath(fileName) == null) return null
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: return null
            if (size < 0L) return null
            val fileType = obj["fileType"]?.jsonPrimitive?.contentOrNull?.ifBlank { "application/octet-stream" }
                ?: "application/octet-stream"
            val sha256 = obj["sha256"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val preview = obj["preview"]?.jsonPrimitive?.contentOrNull
            return TransferFileMeta(id, fileName, size, fileType, sha256, preview)
        }
    }
}

internal fun formatBytes(bytes: Long): String {
    val v = bytes.coerceAtLeast(0L)
    return when {
        v < 1024L -> "$v B"
        v < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", v / 1024.0)
        v < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", v / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", v / (1024.0 * 1024.0 * 1024.0))
    }
}

internal fun formatSpeed(bytesPerSec: Long): String =
    if (bytesPerSec <= 0L) "计算中" else "${formatBytes(bytesPerSec)}/s"

internal fun formatEta(seconds: Long): String = when {
    seconds < 0L -> "计算中"
    seconds == 0L -> "即将完成"
    seconds < 60L -> "${seconds} 秒"
    seconds < 3600L -> "${seconds / 60} 分 ${String.format(Locale.US, "%02d", seconds % 60)} 秒"
    else -> "${seconds / 3600} 小时 ${String.format(Locale.US, "%02d", (seconds % 3600) / 60)} 分"
}

internal fun formatTimestamp(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(ms))

internal fun deviceTypeLabel(type: String): String = when (type.lowercase()) {
    "mobile" -> "手机"
    "desktop" -> "电脑"
    "web" -> "网页"
    "headless" -> "无头设备"
    "server" -> "服务端"
    else -> "局域网设备"
}

internal fun sendAttachment(socket: Socket, target: InetSocketAddress, keys: KeyPair, alias: String,
                            file: Attachment, source: InputStream, progress: (Long) -> Unit): String {
    socket.connect(target, 5000)
    socket.soTimeout = 30000
    val channel = SecureChannel.handshake(socket.getInputStream(), socket.getOutputStream(), initiator = true)
    val input = channel.input
    val output = channel.output
    val proof = channel.attachmentProof(keys)
    output.write(ScreenWire.frame(ATTACHMENT, proof))
    output.flush()
    val id = UUID.randomUUID().toString()
    val info = PeerInfo(
        alias = alias,
        version = "2.2",
        deviceType = "mobile",
        fingerprint = UUID.randomUUID().toString(),
        port = ScreenWire.SCREEN_PORT,
        protocol = "http",
    )
    val meta = TransferFileMeta(id = id, fileName = file.name, size = file.size, fileType = file.type)
    val body = buildJsonObject {
        put("info", info.toJson())
        putJsonObject("files") { put(id, meta.toJson()) }
    }.toString().encodeToByteArray()
    output.post(PREPARE, body.size.toLong(), "application/json")
    output.write(body)
    output.flush()
    val response = input.metadata(input.response().size)
    val session = response.getValue("sessionId").jsonPrimitive.content
    val token = response["files"]?.jsonObject?.get(id)?.jsonPrimitive?.content ?: throw IOException("电脑拒绝接收")
    output.post(uploadRoute(session, id, token), file.size, "application/octet-stream")
    // 加密层每次 flush 封装一个记录，分块发送，避免把整份文件攒在内存里。
    val buffer = ByteArray(TRANSFER_CHUNK_BYTES)
    var count = 0L
    while (count < file.size) {
        val n = source.read(buffer, 0, minOf(buffer.size.toLong(), file.size - count).toInt())
        if (n < 0) throw EOFException("附件已变化，请重新选择")
        count += n
        if (count == file.size && source.read() != -1) throw IOException("附件已变化，请重新选择")
        output.write(buffer, 0, n)
        output.flush()
        progress(count)
    }
    if (file.size == 0L && source.read() != -1) throw IOException("附件已变化，请重新选择")
    output.flush()
    return input.response().path ?: throw IOException("电脑未返回保存路径")
}
