package app.phoneinput.desktop.share

import app.phoneinput.desktop.win.Ole32
import app.phoneinput.desktop.win.checkHr
import app.phoneinput.desktop.win.guidMemory
import app.phoneinput.secure.SecureChannel
import app.phoneinput.transfer.*
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.serialization.json.*
import java.io.*
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID

private interface ShellFolders : StdCallLibrary {
    fun SHGetKnownFolderPath(id: Pointer, flags: Int, token: Pointer?, path: PointerByReference): Int
}

internal fun downloads(): Path {
    if (!System.getProperty("os.name").startsWith("Windows")) return Path.of(System.getProperty("user.home"), "Downloads")
    val shell = Native.load("shell32", ShellFolders::class.java)
    val path = PointerByReference()
    guidMemory("374DE290-123F-4565-9164-39C4925E467B").use { id ->
        checkHr(shell.SHGetKnownFolderPath(id, 0, null, path), "读取下载目录")
    }
    return try { Path.of(path.value.getWideString(0)) } finally { Ole32.instance.CoTaskMemFree(path.value) }
}

// 始终先写同目录临时文件。最终移动不用 REPLACE_EXISTING，同名文件保留原件。
internal fun placeFile(temp: Path, name: String): Path {
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    for (i in 0..9999) {
        val next = if (i == 0) name else name.take(dot) + " ($i)" + name.substring(dot)
        try {
            return Files.move(temp, temp.resolveSibling(next))
        } catch (_: FileAlreadyExistsException) { continue }
    }
    throw IOException("同名文件过多")
}

private fun OutputStream.reply(status: String, json: String = "", path: Path? = null) {
    val extra = if (path != null) {
        mapOf(PATH_HEADER to Base64.getEncoder().encodeToString(path.toAbsolutePath().toString().encodeToByteArray()))
    } else emptyMap()
    writeHttpReply(status, json, extraHeaders = extra, close = false)
}

internal fun receiveAttachment(channel: SecureChannel, proof: ByteArray, allowed: (String) -> Boolean, directory: () -> Path = ::downloads) {
    val output = channel.output
    val input = channel.input
    val identity = channel.verifyAttachment(proof)
    if (!allowed(identity)) return output.reply("403 Forbidden")
    try {
        val prepare = input.httpHead()
        require(prepare.line == "POST $PREPARE HTTP/1.1")
        val request = input.metadata(prepare.size)
        val files = request.getValue("files").jsonObject
        require(files.size == 1)
        val id = files.keys.single()
        val file = files.getValue(id).jsonObject
        require(id.length in 1..128 && file.getValue("id").jsonPrimitive.content == id)
        val name = file.getValue("fileName").jsonPrimitive.content
        val size = file.getValue("size").jsonPrimitive.long
        require(validFileName(name) && size >= 0)
        val dir = Files.createDirectories(directory())
        if (Files.getFileStore(dir).usableSpace < size) return output.reply("507 Insufficient Storage")
        val session = UUID.randomUUID().toString()
        val token = UUID.randomUUID().toString()
        output.reply("200 OK", buildJsonObject {
            put("sessionId", session)
            putJsonObject("files") { put(id, token) }
        }.toString())
        val upload = input.httpHead()
        if (upload.line == "POST $API/cancel?sessionId=$session HTTP/1.1") return output.reply("200 OK")
        if (upload.line != "POST ${uploadRoute(session, id, token)} HTTP/1.1" || !allowed(identity)) return output.reply("403 Forbidden")
        require(upload.size == size)
        val temp = Files.createTempFile(dir, ".phoneinput-", ".part")
        try {
            Files.newOutputStream(temp).use { sink ->
                val buffer = ByteArray(128 * 1024)
                var remaining = size
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) throw EOFException()
                    if (!allowed(identity)) return output.reply("403 Forbidden")
                    sink.write(buffer, 0, count)
                    remaining -= count
                }
            }
            if (!allowed(identity)) return output.reply("403 Forbidden")
            output.reply("200 OK", path = placeFile(temp, name))
        } finally {
            Files.deleteIfExists(temp)
        }
    } catch (_: IllegalArgumentException) {
        output.reply("400 Bad Request")
    } catch (_: NoSuchElementException) {
        output.reply("400 Bad Request")
    } catch (_: IOException) {
        output.reply("500 Internal Server Error")
    }
}
