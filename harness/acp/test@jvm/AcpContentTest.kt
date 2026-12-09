@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import com.agentclientprotocol.model.v2.*
import kinuvo.harness.ExecutionInput
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import java.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

val AcpContentTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("named inputs are sent as text blocks") {
        val input = ExecutionInput("Read", inputs = listOf(MessageInput("data", "value")))
        assertEquals("Read\n\n<input name=\"data\">\nvalue\n</input>", (input.content(ExecutionCapabilities()).single() as ContentBlock.Text).text)
    }

    test("surface action includes resolved context") {
        val context = buildJsonObject { put("name", "Alex") }
        val action = SurfaceAction(ToolCallId("call"), "plan", "save", "submit", context, context)
        val text = (ExecutionInput("Save plan", action = action).content(ExecutionCapabilities()).single() as ContentBlock.Text).text
        assertEquals(action.modelText("Save plan"), text)
    }

    test("negotiated images and text resources exclude files") {
        assertTrue((null as PromptCapabilities?).supportedMimeTypes().isEmpty())
        val types = PromptCapabilities(image = PromptImageCapabilities(), embeddedContext = PromptEmbeddedContextCapabilities()).supportedMimeTypes()
        assertTrue("image/png" in types); assertTrue("application/json" in types); assertFalse("application/pdf" in types)
        val capabilities = ExecutionCapabilities(supportedMimeTypes = types)
        val document = AttachmentData(Attachment("d", "data.json", "application/json", 2), Base64.getEncoder().encodeToString("{}".toByteArray()))
        val image = AttachmentData(Attachment("i", "image.png", "image/png", 1), "AA==")
        val blocks = ExecutionInput("", listOf(image, document)).content(capabilities)
        assertIs<ContentBlock.Image>(blocks[0]); assertIs<ContentBlock.Resource>(blocks[1])
        assertFailsWith<IllegalArgumentException> { ExecutionInput("", listOf(image)).content(ExecutionCapabilities()) }
        assertFailsWith<IllegalArgumentException> { ExecutionInput("").content(capabilities) }
    }
}
