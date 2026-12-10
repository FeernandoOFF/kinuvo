@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import com.agentclientprotocol.model.v2.SessionConfigOption
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.execution.HarnessConfigOption
import kinuvo.protocol.execution.HarnessOptionCategory
import kinuvo.protocol.execution.HarnessOptionValue
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The options a session setup result offers: its ACP config options (select ones; boolean options are not read yet),
 * else its deprecated session modes as one [HarnessConfigOption.legacyMode] option.
 */
internal fun harnessOptions(result: JsonObject): List<HarnessConfigOption> =
    (result["configOptions"] as? JsonArray)?.let(::configOptions)?.takeIf { it.isNotEmpty() } ?: listOfNotNull((result["modes"] as? JsonObject)?.let(::legacyModes))

internal fun List<SessionConfigOption>.harnessOptions(): List<HarnessConfigOption> =
    configOptions(ProtocolJson.encodeToJsonElement(ListSerializer(SessionConfigOption.serializer()), this) as JsonArray)

internal fun configOptions(options: JsonArray): List<HarnessConfigOption> = options.mapNotNull { element ->
    val o = element as? JsonObject ?: return@mapNotNull null
    val id = o.text("id") ?: o.text("configId") ?: return@mapNotNull null
    if (o.text("type") != null && o.text("type") != "select") return@mapNotNull null
    val values = (o["options"] as? JsonArray).orEmpty().flatMap { v ->
        val entry = v as? JsonObject ?: return@flatMap emptyList()
        (entry["options"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: listOf(entry)
    }.mapNotNull { v -> v.text("value")?.let { HarnessOptionValue(it, v.text("name") ?: it, v.text("description")) } }
    if (values.isEmpty()) return@mapNotNull null
    HarnessConfigOption(id, o.text("name") ?: id, o.text("category"), values, o.text("currentValue"), o.text("description"))
}

internal fun legacyModes(modes: JsonObject): HarnessConfigOption? {
    val values = (modes["availableModes"] as? JsonArray).orEmpty().mapNotNull { m ->
        (m as? JsonObject)?.let { o -> o.text("id")?.let { HarnessOptionValue(it, o.text("name") ?: it, o.text("description")) } }
    }
    if (values.isEmpty()) return null
    return HarnessConfigOption(HarnessOptionCategory.MODE, "Mode", HarnessOptionCategory.MODE, values, modes.text("currentModeId"), legacyMode = true)
}
