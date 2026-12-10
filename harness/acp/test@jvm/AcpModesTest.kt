@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import de.infix.testBalloon.framework.core.testSuite

import com.agentclientprotocol.model.v2.SessionConfigOption
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.execution.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import kotlin.test.*

private val configOptions = """[
  {"id":"mode","name":"Session Mode","category":"mode","type":"select","currentValue":"default",
   "options":[{"value":"default","name":"Manual","description":"Always ask"},{"value":"bypassPermissions","name":"Bypass permissions"}]},
  {"id":"model","name":"Model","category":"model","type":"select","currentValue":"m1",
   "options":[{"group":"g","name":"Group","options":[{"value":"m1","name":"Model 1"},{"value":"m2","name":"Model 2"}]}]},
  {"id":"effort","name":"Effort","category":"thought_level","type":"select","currentValue":"medium","options":[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"}]},
  {"id":"fast","name":"Fast","type":"boolean","currentValue":true}
]"""

val AcpModesTest by testSuite {
    test("config options become harness options") {
        val options = harnessOptions(buildJsonObject { put("sessionId", "s"); put("configOptions", Json.parseToJsonElement(configOptions)) })
        assertEquals(listOf("mode", "model", "effort"), options.map { it.id })
        assertEquals(HarnessConfigOption("mode", "Session Mode", HarnessOptionCategory.MODE,
            listOf(HarnessOptionValue("default", "Manual", "Always ask"), HarnessOptionValue("bypassPermissions", "Bypass permissions")), "default"), options[0])
        assertEquals(listOf("m1", "m2"), options[1].values.map { it.id })
        assertEquals(HarnessOptionCategory.THOUGHT_LEVEL, options[2].category)
        assertTrue(options.none { it.legacyMode })
    }

    test("v2 SDK config options read the same") {
        val sdk = ProtocolJson.decodeFromString(ListSerializer(SessionConfigOption.serializer()), configOptions.replace("\"id\":", "\"configId\":").replace("\"group\":", "\"groupId\":"))
        assertEquals(harnessOptions(buildJsonObject { put("configOptions", Json.parseToJsonElement(configOptions)) }), sdk.harnessOptions())
    }

    test("legacy modes are read when no config options are offered") {
        val result = Json.parseToJsonElement("""{"sessionId":"s","configOptions":[],"modes":{"currentModeId":"ask",
            "availableModes":[{"id":"ask","name":"Ask"},{"id":"code","name":"Code","description":"Full tools"}]}}""").jsonObject
        val mode = harnessOptions(result).single()
        assertTrue(mode.legacyMode)
        assertEquals(HarnessOptionCategory.MODE, mode.category)
        assertEquals("ask", mode.current)
        assertEquals(listOf(HarnessOptionValue("ask", "Ask"), HarnessOptionValue("code", "Code", "Full tools")), mode.values)
    }

    test("config options win over legacy modes, and nothing offered is empty") {
        val both = buildJsonObject {
            put("configOptions", Json.parseToJsonElement(configOptions))
            putJsonObject("modes") { put("currentModeId", "x"); putJsonArray("availableModes") { addJsonObject { put("id", "x"); put("name", "X") } } }
        }
        assertTrue(harnessOptions(both).none { it.legacyMode })
        assertTrue(harnessOptions(buildJsonObject { put("sessionId", "s") }).isEmpty())
    }

    test("the session options capability is read from v2 and v1 initialize results") {
        assertTrue(Json.parseToJsonElement("""{"capabilities":{"session":{"options":{}}}}""").jsonObject.offersSessionOptions())
        assertTrue(Json.parseToJsonElement("""{"agentCapabilities":{"sessionCapabilities":{"options":{}}}}""").jsonObject.offersSessionOptions())
        assertFalse(Json.parseToJsonElement("""{"capabilities":{"session":{"options":null}}}""").jsonObject.offersSessionOptions())
        assertFalse(null.offersSessionOptions())
    }
}
