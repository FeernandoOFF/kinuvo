package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kinuvo.server.store.FileAttachments
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.test.*

private class AttachmentsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val AttachmentsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AttachmentsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("sends attachment only and replays after restart") {
            with(it) {
                val home = temporaryDirectories.create("attachment-server").toFile()
                val seen = CompletableDeferred<Message.User>()
                val harness = JvmAgentRuntime(Path(home.path), modelFactory = { scriptedModel { prompt, _ ->
                    val history = prompt.messages
                    seen.complete(history.filterIsInstance<Message.User>().last())
                    flowOf(StreamFrame.TextDelta("done"), StreamFrame.End())
                } })
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0, schedule = false)
                val client = KinuvoClient("ws://127.0.0.1:$port/ws", "test", pairingCode = server.auth.currentPairingCode())
                try { withTimeout(30_000) {
                    client.connect()
                    val a = client.call(AttachmentOperations.Upload, UploadAttachmentParams("note.md", Base64.encode("read me".encodeToByteArray())))
                    val sent = client.call(ChatOperations.Send, SendParams(AgentId("default"), text = "", attachments = listOf(a.id)))
                    val message = seen.await()
                    assertTrue(message.parts.none { it is MessagePart.Attachment })
                    assertTrue(message.parts.filterIsInstance<MessagePart.Text>().any { "File: note.md\n" in it.text })
                    assertEquals("read me", Base64.decode(client.call(AttachmentOperations.Get, AttachmentRef(a.id)).base64).decodeToString())
                    assertFails { client.call(ChatOperations.Send, SendParams(AgentId("default"), attachments = listOf("../bad"), text = "")) }
                    assertFails { client.call(ChatOperations.Send, SendParams(AgentId("default"), attachments = List(5) { a.id }, text = "")) }
                    assertFails { client.call(ChatOperations.Send, SendParams(AgentId("default"), text = "")) }
                    client.close()
                    server.stop()
                    val restored = JvmAgentRuntime(Path(home.path))
                    val agent = restored.store.agents().first { it.id.value == "default" }
                    assertEquals("note.md", restored.store.sessions(agent.id).first { it.id == sent.sessionId }.title)
                    assertEquals(listOf(a), restored.store.entries(agent.id, sent.sessionId).filterIsInstance<SessionEntry.UserMessage>().single().attachments)
                    assertEquals("read me", restored.attachments.bytes(a).decodeToString())
                } } finally { client.close(); server.stop(); home.deleteRecursively() }
            }
        }

        test("applies exif rotation before dropping metadata") {
            with(it) {
                val raw = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(80, 40, BufferedImage.TYPE_INT_RGB), "jpeg", it) }.toByteArray()
                val tiff = byteArrayOf(73, 73, 42, 0, 8, 0, 0, 0, 1, 0, 18, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0)
                val exif = "Exif\u0000\u0000".encodeToByteArray() + tiff
                val tagged = raw.copyOfRange(0, 2) + byteArrayOf(255.toByte(), 225.toByte(), 0, (exif.size + 2).toByte()) + exif + raw.copyOfRange(2, raw.size)
                val prepared = prepareAttachment(UploadAttachmentParams("portrait.jpg", Base64.encode(tagged)))
                val image = ImageIO.read(ByteArrayInputStream(Base64.decode(prepared.base64)))
                assertEquals(40, image.width)
                assertEquals(80, image.height)
            }
        }

        test("bounds images and writes fresh pixels without metadata") {
            with(it) {
                val raw = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(3000, 1500, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
                val prepared = prepareAttachment(UploadAttachmentParams("screenshot.png", Base64.encode(raw)))
                assertEquals("screenshot.jpg", prepared.name)
                val image = ImageIO.read(ByteArrayInputStream(Base64.decode(prepared.base64)))
                assertEquals(2048, image.width)
                assertEquals(1024, image.height)
                assertFails { prepareAttachment(UploadAttachmentParams("fake.png", Base64.encode("bad".encodeToByteArray()))) }
            }
        }

        test("unreadable images and text are refused as invalid files") {
            with(it) {
                val damaged = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16) + ByteArray(64) { 0x41 }
                assertEquals("Couldn't read image", assertFailsWith<IllegalArgumentException> { prepareAttachment(UploadAttachmentParams("photo.jpg", Base64.encode(damaged))) }.message)
                val files = FileAttachments(Path(temporaryDirectories.create("attachments").toString()))
                val latin1 = byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte())
                assertEquals("This file isn't plain text", assertFailsWith<IllegalArgumentException> { files.upload(UploadAttachmentParams("note.txt", Base64.encode(latin1))) }.message)
            }
        }
    }
}
