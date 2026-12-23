package app.phoneinput.desktop.share

import app.phoneinput.transfer.*
import kotlinx.serialization.json.*
import java.io.FilterInputStream
import java.io.InputStream
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.prefs.Preferences
import kotlin.test.*

class LocalSendLanTest {
    private class NodeFixture(val alias: String, val root: Path, val deviceType: String) : AutoCloseable {
        val prefsNodeName = "app/phoneinput/test-${UUID.randomUUID()}"
        val prefs: Preferences = Preferences.userRoot().node(prefsNodeName)
        val saveDir: Path = Files.createDirectories(root.resolve("recv"))
        val srcDir: Path = Files.createDirectories(root.resolve("send"))
        val historyFile = root.resolve("history.json").toFile()
        val platform = DesktopTransferPlatform(alias, prefs, historyFile).apply {
            setSaveDir(saveDir)
        }
        val service = LocalSendService(platform, preferredPort = 0, enableDiscovery = false).apply { start() }
        val peerEntry: PeerEntry
            get() = PeerEntry(service.selfInfo(), "127.0.0.1", System.currentTimeMillis(), online = true)

        override fun close() {
            service.close()
            runCatching { prefs.removeNode() }
            runCatching { root.toFile().deleteRecursively() }
        }
    }

    private fun awaitUntil(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(20)
        }
        fail("等待条件超时（${timeoutMs}ms）")
    }

    private fun rawPost(port: Int, route: String, body: ByteArray, contentType: String = "application/json"): Pair<String, String> {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            out.writeHttpRequest("POST", route, "127.0.0.1:$port", body.size.toLong(), contentType, close = true)
            if (body.isNotEmpty()) out.write(body)
            out.flush()
            val input = sock.getInputStream()
            val head = input.httpHead(allowMissingLength = true, allowChunked = true)
            val status = head.line.split(' ').getOrNull(1).orEmpty()
            val respBody = if (head.size > 0L || head.chunked) input.readBodyBytes(head, MAX_METADATA).decodeToString() else ""
            return status to respBody
        }
    }

    @Test fun bidirectionalFilesFoldersAndDuplicateRename() {
        val a = NodeFixture("电脑 A", Files.createTempDirectory("ls-a"), "desktop")
        val b = NodeFixture("手机 B", Files.createTempDirectory("ls-b"), "mobile")
        try {
            a.service.setAutoAccept(true)
            b.service.setAutoAccept(true)

            val binaryData = ByteArray(310_007) { (it * 31).toByte() }
            val binFile = a.srcDir.resolve("photo.jpg").also { Files.write(it, binaryData) }
            val emptyFile = a.srcDir.resolve("empty.bin").also { Files.write(it, byteArrayOf()) }
            val nested = a.srcDir.resolve("folder/sub/note.txt").also {
                Files.createDirectories(it.parent)
                Files.writeString(it, "你好随心控\n第二行")
            }

            // A -> B：多文件 + 空文件 + 文件夹嵌套路径。
            a.service.addItems(
                listOf(
                    QueuedItem(UUID.randomUUID().toString(), binFile.fileName.toString(), "photo.jpg", binaryData.size.toLong(), "image/jpeg", sourceRef = binFile.toString()),
                    QueuedItem(UUID.randomUUID().toString(), emptyFile.fileName.toString(), "empty.bin", 0L, "application/octet-stream", sourceRef = emptyFile.toString()),
                    QueuedItem(UUID.randomUUID().toString(), nested.fileName.toString(), "folder/sub/note.txt", Files.size(nested), "text/plain", sourceRef = nested.toString()),
                ),
            )
            a.service.sendQueueTo(b.peerEntry)

            awaitUntil {
                a.service.state.value.history.count { it.status == TransferStatus.Completed } == 3 &&
                    b.service.state.value.history.count { it.status == TransferStatus.Completed } == 3
            }
            assertContentEquals(binaryData, Files.readAllBytes(b.saveDir.resolve("photo.jpg")))
            assertEquals(0L, Files.size(b.saveDir.resolve("empty.bin")))
            assertEquals("你好随心控\n第二行", Files.readString(b.saveDir.resolve("folder/sub/note.txt")))

            // 同名文件再次发送保留原件并重命名为 photo (1).jpg。
            a.service.addItems(
                listOf(QueuedItem(UUID.randomUUID().toString(), "photo.jpg", "photo.jpg", 4L, "image/jpeg", sourceRef = a.srcDir.resolve("photo2.jpg").also { Files.write(it, byteArrayOf(1, 2, 3, 4)) }.toString())),
            )
            a.service.sendQueueTo(b.peerEntry)
            awaitUntil { b.service.state.value.history.count { it.status == TransferStatus.Completed } == 4 }
            assertContentEquals(binaryData, Files.readAllBytes(b.saveDir.resolve("photo.jpg")))
            assertContentEquals(byteArrayOf(1, 2, 3, 4), Files.readAllBytes(b.saveDir.resolve("photo (1).jpg")))

            // B -> A：反向传输。
            val replyData = "reverse-transfer-ok".encodeToByteArray()
            val replyFile = b.srcDir.resolve("reply.txt").also { Files.write(it, replyData) }
            b.service.addItems(
                listOf(QueuedItem(UUID.randomUUID().toString(), "reply.txt", "reply.txt", replyData.size.toLong(), "text/plain", sourceRef = replyFile.toString())),
            )
            b.service.sendQueueTo(a.peerEntry)
            awaitUntil { a.service.state.value.history.any { it.direction == TransferDirection.Receive && it.fileName == "reply.txt" && it.status == TransferStatus.Completed } }
            assertContentEquals(replyData, Files.readAllBytes(a.saveDir.resolve("reply.txt")))
        } finally {
            a.close()
            b.close()
        }
    }

    @Test fun textMessageShowsConfirmationAndSavesInlineWithoutTempFile() {
        val a = NodeFixture("发送端", Files.createTempDirectory("ls-ta"), "desktop")
        val b = NodeFixture("接收端", Files.createTempDirectory("ls-tb"), "mobile")
        try {
            val message = "你好，局域网文本互传测试！https://example.com"
            a.service.sendTextNow(b.peerEntry, message)

            awaitUntil { b.service.state.value.incomingOffer != null }
            val offer = b.service.state.value.incomingOffer!!
            assertTrue(offer.isTextOnly)
            assertEquals(message, offer.firstTextPreview)
            assertEquals("发送端", offer.sender.alias)

            b.service.acceptIncoming()
            awaitUntil {
                b.service.state.value.history.any { it.isText && it.status == TransferStatus.Completed } &&
                    a.service.state.value.history.any { it.isText && it.status == TransferStatus.Completed }
            }
            val received = b.service.state.value.history.first { it.isText }
            assertEquals(message, received.textContent)
            assertTrue(b.saveDir.toFile().listFiles().isNullOrEmpty())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test fun rejectIncomingWritesNothingAndRecordsRejected() {
        val a = NodeFixture("发送端", Files.createTempDirectory("ls-ra"), "desktop")
        val b = NodeFixture("接收端", Files.createTempDirectory("ls-rb"), "mobile")
        try {
            val file = a.srcDir.resolve("secret.bin").also { Files.write(it, ByteArray(1024) { 7 }) }
            a.service.addItems(listOf(QueuedItem(UUID.randomUUID().toString(), "secret.bin", "secret.bin", 1024L, sourceRef = file.toString())))
            a.service.sendQueueTo(b.peerEntry)

            awaitUntil { b.service.state.value.incomingOffer != null }
            b.service.rejectIncoming()

            awaitUntil {
                a.service.state.value.history.any { it.status == TransferStatus.Rejected } &&
                    b.service.state.value.history.any { it.status == TransferStatus.Rejected }
            }
            assertTrue(b.saveDir.toFile().listFiles().isNullOrEmpty())
        } finally {
            a.close()
            b.close()
        }
    }

    @Test fun cancelMidTransferDeletesTempFile() {
        val root = Files.createTempDirectory("ls-cancel")
        val saveDir = Files.createDirectories(root.resolve("recv"))
        val prefs = Preferences.userRoot().node("app/phoneinput/test-${UUID.randomUUID()}")
        val platform = DesktopTransferPlatform("接收端", prefs, root.resolve("h.json").toFile()).apply { setSaveDir(saveDir) }
        val service = LocalSendService(platform, preferredPort = 0, enableDiscovery = false).apply { start() }
        try {
            service.setAutoAccept(true)
            val totalSize = 4L * 1024 * 1024
            val firstChunkSent = CountDownLatch(1)
            val release = CountDownLatch(1)
            val peer = PeerEntry(service.selfInfo(), "127.0.0.1", System.currentTimeMillis())
            val senderInfo = PeerInfo(alias = "发送端", fingerprint = "sender-cancel-fp", deviceType = "desktop")
            val meta = TransferFileMeta(id = "f1", fileName = "big.bin", size = totalSize)
            val sessionId = java.util.concurrent.atomic.AtomicReference("")

            val worker = Thread {
                val slow = object : InputStream() {
                    private var readCount = 0L
                    override fun read(): Int = if (readCount++ < totalSize) 1 else -1
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (readCount >= totalSize) return -1
                        if (readCount > 0) {
                            firstChunkSent.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                        val n = minOf(len.toLong(), 128 * 1024L, totalSize - readCount).toInt()
                        for (i in 0 until n) b[off + i] = 0x5A
                        readCount += n
                        return n
                    }
                }
                sendLocalSendSession(
                    peer = peer,
                    selfInfo = senderInfo,
                    files = listOf(meta),
                    openStream = { slow },
                    isCancelled = { release.count == 0L },
                    onSessionCreated = { sessionId.set(it) },
                )
            }
            worker.start()
            assertTrue(firstChunkSent.await(5, TimeUnit.SECONDS))
            awaitUntil { service.state.value.tasks.any { it.status == TransferStatus.Active } }
            assertTrue(sessionId.get().isNotBlank())
            sendCancel(peer, sessionId.get())
            release.countDown()
            worker.join(5_000)

            awaitUntil { service.state.value.history.any { it.status == TransferStatus.Cancelled } }
            assertFalse(Files.exists(saveDir.resolve("big.bin")))
            assertTrue(saveDir.toFile().listFiles().orEmpty().none { it.name.endsWith(".part") })
        } finally {
            service.close()
            runCatching { prefs.removeNode() }
            runCatching { root.toFile().deleteRecursively() }
        }
    }

    @Test fun rejectsTraversalReservedNamesAndSha256Mismatch() {
        val node = NodeFixture("校验端", Files.createTempDirectory("ls-sec"), "desktop")
        try {
            node.service.setAutoAccept(true)
            val port = node.service.state.value.listenPort
            val caller = PeerInfo(alias = "测试", fingerprint = "sec-fp").toJson()

            for (bad in listOf("../evil", "a/../b", "sub\\file", "CON.txt", "foo:bar", "dir/CON", "尾点.", "/abs/path")) {
                val payload = buildJsonObject {
                    put("info", caller)
                    putJsonObject("files") {
                        putJsonObject("id1") {
                            put("id", "id1")
                            put("fileName", bad)
                            put("size", 1)
                            put("fileType", "text/plain")
                        }
                    }
                }.toString().encodeToByteArray()
                val (status, _) = rawPost(port, PREPARE, payload)
                assertEquals("400", status, "应拒绝非法路径: $bad")
            }

            // SHA-256 不匹配返回 422 且不落地。
            val content = "hello-sha".encodeToByteArray()
            val prepareBody = buildJsonObject {
                put("info", caller)
                putJsonObject("files") {
                    putJsonObject("id1") {
                        put("id", "id1")
                        put("fileName", "check.txt")
                        put("size", content.size)
                        put("fileType", "text/plain")
                        put("sha256", "0".repeat(64))
                    }
                }
            }.toString().encodeToByteArray()
            val (prepStatus, prepJson) = rawPost(port, PREPARE, prepareBody)
            assertEquals("200", prepStatus)
            val parsed = Json.parseToJsonElement(prepJson).jsonObject
            val sid = parsed.getValue("sessionId").jsonPrimitive.content
            val token = parsed.getValue("files").jsonObject.getValue("id1").jsonPrimitive.content
            val (uploadStatus, _) = rawPost(port, uploadRoute(sid, "id1", token), content, "text/plain")
            assertEquals("422", uploadStatus)
            assertTrue(node.saveDir.toFile().listFiles().isNullOrEmpty())
        } finally {
            node.close()
        }
    }

    @Test fun infoRegisterChunkedAndHelpersWork() {
        val node = NodeFixture("发现端", Files.createTempDirectory("ls-disc"), "desktop")
        try {
            node.service.setAutoAccept(true)
            val port = node.service.state.value.listenPort

            // GET /info
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                out.writeHttpRequest("GET", INFO, "127.0.0.1:$port", 0L, close = true)
                out.flush()
                val input = sock.getInputStream()
                val head = input.httpHead(allowMissingLength = true, allowChunked = true)
                assertTrue(head.line.contains("200"))
                val info = PeerInfo.fromJson(Json.parseToJsonElement(input.readBodyBytes(head, MAX_METADATA).decodeToString()).jsonObject)
                assertEquals("发现端", info?.alias)
            }

            // POST /register 录入外部设备，同时忽略自身 fingerprint。
            val other = PeerInfo(alias = "官方 LocalSend", deviceModel = "Pixel", deviceType = "mobile", fingerprint = "official-fp", port = 53317, protocol = "https")
            val (regStatus, _) = rawPost(port, REGISTER, other.toJson().toString().encodeToByteArray())
            assertEquals("200", regStatus)
            assertEquals(1, node.service.state.value.peers.size)
            assertEquals("官方 LocalSend", node.service.state.value.peers.first().alias)

            val selfEcho = node.service.selfInfo().toJson().toString().encodeToByteArray()
            rawPost(port, REGISTER, selfEcho)
            assertEquals(1, node.service.state.value.peers.size)

            // Transfer-Encoding: chunked 上传。
            val payload = "chunked-data-12345".encodeToByteArray()
            val prep = buildJsonObject {
                put("info", other.toJson())
                putJsonObject("files") {
                    putJsonObject("c1") {
                        put("id", "c1")
                        put("fileName", "chunk.txt")
                        put("size", payload.size)
                        put("fileType", "text/plain")
                    }
                }
            }.toString().encodeToByteArray()
            val (_, prepJson) = rawPost(port, PREPARE, prep)
            val obj = Json.parseToJsonElement(prepJson).jsonObject
            val sid = obj.getValue("sessionId").jsonPrimitive.content
            val token = obj.getValue("files").jsonObject.getValue("c1").jsonPrimitive.content
            Socket("127.0.0.1", port).use { sock ->
                val out = sock.getOutputStream()
                val header = "POST ${uploadRoute(sid, "c1", token)} HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                out.write(header.encodeToByteArray())
                val hex = Integer.toHexString(payload.size)
                out.write("$hex\r\n".encodeToByteArray())
                out.write(payload)
                out.write("\r\n0\r\n\r\n".encodeToByteArray())
                out.flush()
                val head = sock.getInputStream().httpHead(allowMissingLength = true, allowChunked = true)
                assertTrue(head.line.contains("200"))
            }
            assertContentEquals(payload, Files.readAllBytes(node.saveDir.resolve("chunk.txt")))

            // 工具函数断言。
            assertEquals("192.168.1.20" to 53317, LocalSendService.parseHostPort("192.168.1.20"))
            assertEquals("192.168.1.20" to 53318, LocalSendService.parseHostPort("http://192.168.1.20:53318"))
            assertEquals("1.0 KB", formatBytes(1024))
            assertEquals("2 分 05 秒", formatEta(125))
            assertEquals("512 B/s", formatSpeed(512))
            assertEquals("/api/localsend/v2/upload", parseQuery(uploadRoute("a b", "id", "tok")).first)
            assertEquals("a b", parseQuery(uploadRoute("a b", "id", "tok")).second["sessionId"])
        } finally {
            node.close()
        }
    }

    @Test fun settingsAndHistoryPersistAndClear() {
        val root = Files.createTempDirectory("ls-persist")
        val prefsNode = "app/phoneinput/test-${UUID.randomUUID()}"
        val prefs = Preferences.userRoot().node(prefsNode)
        val historyFile = root.resolve("history.json").toFile()
        val customDir = Files.createDirectories(root.resolve("custom"))
        try {
            val p1 = DesktopTransferPlatform("初始名", prefs, historyFile)
            p1.saveAlias("我的工作站")
            p1.saveAutoAccept(true)
            p1.setSaveDir(customDir)
            val record = TransferHistoryItem(
                id = "h1",
                direction = TransferDirection.Receive,
                peerAlias = "小米 17",
                fileName = "报告.pdf",
                size = 2048L,
                timestampMs = 1_700_000_000_000L,
                status = TransferStatus.Completed,
                savedLocation = customDir.resolve("报告.pdf").toString(),
            )
            p1.saveHistory(listOf(record))

            val p2 = DesktopTransferPlatform("初始名", prefs, historyFile)
            val s2 = p2.loadSettings()
            assertEquals("我的工作站", s2.alias)
            assertTrue(s2.autoAccept)
            assertEquals(customDir.toAbsolutePath().toString(), s2.savePathDisplay)
            val loaded = p2.loadHistory()
            assertEquals(1, loaded.size)
            assertEquals("报告.pdf", loaded[0].fileName)
            assertEquals(TransferStatus.Completed, loaded[0].status)

            p2.saveHistory(emptyList())
            assertTrue(p2.loadHistory().isEmpty())
        } finally {
            runCatching { prefs.removeNode() }
            runCatching { root.toFile().deleteRecursively() }
        }
    }

    @Test fun multicastJsonSchemaMatchesLocalSendV2() {
        val info = PeerInfo(
            alias = "随心控电脑",
            version = "2.1",
            deviceModel = "Windows 11",
            deviceType = "desktop",
            fingerprint = "fp-123",
            port = 53317,
            protocol = "http",
            download = false,
        )
        val json = info.toJson(announce = true)
        assertEquals("随心控电脑", json["alias"]?.jsonPrimitive?.content)
        assertEquals("2.1", json["version"]?.jsonPrimitive?.content)
        assertEquals("desktop", json["deviceType"]?.jsonPrimitive?.content)
        assertEquals(53317, json["port"]?.jsonPrimitive?.int)
        assertEquals("http", json["protocol"]?.jsonPrimitive?.content)
        assertEquals(false, json["download"]?.jsonPrimitive?.boolean)
        assertEquals(true, json["announce"]?.jsonPrimitive?.boolean)
        assertEquals(info, PeerInfo.fromJson(json))
    }
}
