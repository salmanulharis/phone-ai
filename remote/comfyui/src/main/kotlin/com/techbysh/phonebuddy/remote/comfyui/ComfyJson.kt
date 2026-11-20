package com.techbysh.phonebuddy.remote.comfyui

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** Pure parsing helpers for ComfyUI responses (unit-tested). */
internal object ComfyJson {
    val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    data class WsMessage(
        val type: String, val promptId: String?, val value: Int?, val max: Int?, val nodeIsNull: Boolean, val error: String?,
    )

    data class OutputImage(val filename: String, val subfolder: String, val type: String)

    /** `/system_stats`: the primary device is `devices[0]`. */
    data class SystemStats(val deviceName: String?, val vramTotalGb: Double?, val vramFreeGb: Double?, val comfyVersion: String?)

    /** One entry of `/api/jobs/{id}`: status is pending, in_progress, completed, failed or cancelled. */
    data class JobStatus(val status: String, val error: String?)

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    fun parseWs(text: String): WsMessage? = runCatching {
        val o = json.parseToJsonElement(text).jsonObject
        val data = o["data"] as? JsonObject
        WsMessage(
            type = o.str("type") ?: return null,
            promptId = data?.str("prompt_id"),
            value = (data?.get("value") as? JsonPrimitive)?.intOrNull,
            max = (data?.get("max") as? JsonPrimitive)?.intOrNull,
            nodeIsNull = data?.containsKey("node") == true && data["node"] is JsonNull,
            error = data?.str("exception_message"),
        )
    }.getOrNull()

    /**
     * Binary frames: 4-byte big-endian event type, then for PREVIEW_IMAGE (1) a 4-byte image
     * format (1 = JPEG, 2 = PNG) followed by the encoded image. Other types are ignored.
     */
    fun previewImage(frame: ByteArray): ByteArray? {
        if (frame.size <= 8) return null
        val type = java.nio.ByteBuffer.wrap(frame, 0, 4).int
        return if (type == 1) frame.copyOfRange(8, frame.size) else null
    }

    fun comboOptions(info: JsonObject, node: String, input: String): List<String> {
        val spec = ((info[node] as? JsonObject)?.get("input") as? JsonObject)?.get("required") as? JsonObject
        val combo = spec?.get(input) as? JsonArray ?: return emptyList()
        // Old format: [[opt, opt]]; newer: ["COMBO", {"options": [...]}].
        val first = combo.firstOrNull()
        val options = when {
            first is JsonArray -> first
            first is JsonPrimitive && first.contentOrNull == "COMBO" -> (combo.getOrNull(1) as? JsonObject)?.get("options") as? JsonArray
            else -> null
        }
        return options?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    }

    fun firstOutputImage(historyEntry: JsonObject, preferredNode: String): OutputImage? {
        val outputs = historyEntry["outputs"] as? JsonObject ?: return null
        val nodes = listOfNotNull(outputs[preferredNode]) + outputs.filterKeys { it != preferredNode }.values
        for (n in nodes) {
            val img = ((n as? JsonObject)?.get("images") as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
            return OutputImage(
                filename = img.str("filename") ?: continue,
                subfolder = img.str("subfolder").orEmpty(),
                type = img.str("type") ?: "output",
            )
        }
        return null
    }

    /** `/models/{folder}`: a JSON array of file names. */
    fun stringArray(body: String): List<String> =
        (json.parseToJsonElement(body) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    fun systemStats(body: String): SystemStats {
        val o = json.parseToJsonElement(body).jsonObject
        val dev = (o["devices"] as? JsonArray)?.firstOrNull() as? JsonObject
        fun gb(k: String) = (dev?.get(k) as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }?.let { it / 1_073_741_824.0 }
        val isCpu = dev?.str("type") == "cpu"
        return SystemStats(
            deviceName = dev?.str("name"),
            // A CPU "device" reports system RAM as VRAM; treat it as having no GPU memory.
            vramTotalGb = if (isCpu) 0.0 else gb("vram_total"),
            vramFreeGb = if (isCpu) 0.0 else gb("vram_free"),
            comfyVersion = (o["system"] as? JsonObject)?.str("comfyui_version"),
        )
    }

    fun jobStatus(body: String): JobStatus? {
        val o = json.parseToJsonElement(body) as? JsonObject ?: return null
        val status = o.str("status") ?: return null
        val err = when (val e = o["execution_error"]) {
            is JsonObject -> e.str("exception_message") ?: e.toString().take(300)
            is JsonPrimitive -> e.contentOrNull
            else -> null
        }
        return JobStatus(status, err)
    }
}
