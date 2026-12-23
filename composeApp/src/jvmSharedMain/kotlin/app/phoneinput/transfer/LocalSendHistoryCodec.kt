package app.phoneinput.transfer

import kotlinx.serialization.json.*

/** 电脑端与手机端共用的传输历史 JSON 编解码（无额外序列化插件依赖）。 */
internal object TransferHistoryCodec {
    fun encode(items: List<TransferHistoryItem>): String = buildJsonArray {
        for (item in items) {
            addJsonObject {
                put("id", item.id)
                put("direction", item.direction.name)
                put("peerAlias", item.peerAlias)
                put("fileName", item.fileName)
                put("size", item.size)
                put("timestampMs", item.timestampMs)
                put("status", item.status.name)
                if (item.savedLocation != null) put("savedLocation", item.savedLocation)
                put("isText", item.isText)
                if (item.textContent != null) put("textContent", item.textContent)
                if (item.error != null) put("error", item.error)
            }
        }
    }.toString()

    fun decode(raw: String): List<TransferHistoryItem> = runCatching {
        Json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val dir = obj["direction"]?.jsonPrimitive?.contentOrNull
                ?.let { runCatching { TransferDirection.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
            val peerAlias = obj["peerAlias"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val fileName = obj["fileName"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            val ts = obj["timestampMs"]?.jsonPrimitive?.longOrNull ?: 0L
            val status = obj["status"]?.jsonPrimitive?.contentOrNull
                ?.let { runCatching { TransferStatus.valueOf(it) }.getOrNull() } ?: TransferStatus.Completed
            TransferHistoryItem(
                id = id,
                direction = dir,
                peerAlias = peerAlias,
                fileName = fileName,
                size = size,
                timestampMs = ts,
                status = status,
                savedLocation = obj["savedLocation"]?.jsonPrimitive?.contentOrNull,
                isText = obj["isText"]?.jsonPrimitive?.booleanOrNull ?: false,
                textContent = obj["textContent"]?.jsonPrimitive?.contentOrNull,
                error = obj["error"]?.jsonPrimitive?.contentOrNull,
            )
        }
    }.getOrDefault(emptyList())
}
