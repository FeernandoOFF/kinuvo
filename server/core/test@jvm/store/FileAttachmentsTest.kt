package kinuvo.server.store

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.protocol.*
import kinuvo.protocol.session.*
import kotlinx.io.files.Path
import kotlin.io.encoding.Base64
import kotlin.test.*

private class FileAttachmentsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val FileAttachmentsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { FileAttachmentsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("persists bytes separately from messages") {
            with(it) {
                val home = temporaryDirectories.create("attachments").toFile()
                try {
                    val store = FileAttachments(Path(home.path))
                    val content = "Name,Value\nSleep,8\n"
                    val a = store.upload(UploadAttachmentParams("journal.csv", Base64.encode(content.encodeToByteArray())))
                    assertEquals("text/csv", a.mimeType)
                    assertEquals(content, FileAttachments(Path(home.path)).bytes(a).decodeToString())
                    val message = SessionEntry.UserMessage("", attachments = listOf(a))
                    val json = ProtocolJson.encodeToString(SessionEntry.serializer(), message)
                    assertFalse(json.contains(Base64.encode(content.encodeToByteArray())))
                    assertEquals(message, ProtocolJson.decodeFromString(SessionEntry.serializer(), json))
                } finally { home.deleteRecursively() }
            }
        }

        test("accepts large text and reads it with its staged path") {
            with(it) {
                val home = temporaryDirectories.create("attachments").toFile()
                try {
                    val store = FileAttachments(Path(home.path))
                    val a = store.upload(UploadAttachmentParams("deck.html", Base64.encode(ByteArray(MAX_TEXT_ATTACHMENT_BYTES + 1) { 65 })))
                    assertEquals(MAX_TEXT_ATTACHMENT_BYTES + 1, store.bytes(a.copy(path = "/ws/.kinuvo/attachments/x")).size)
                } finally { home.deleteRecursively() }
            }
        }

        test("rejects paths forged metadata oversize and binary text") {
            with(it) {
                val home = temporaryDirectories.create("attachments").toFile()
                try {
                    val store = FileAttachments(Path(home.path))
                    fun upload(name: String, bytes: ByteArray = "ok".encodeToByteArray()) = store.upload(UploadAttachmentParams(name, Base64.encode(bytes)))
                    assertFailsWith<IllegalArgumentException> { upload("../private.txt") }
                    assertFailsWith<IllegalArgumentException> { store.get("../private") }
                    assertFailsWith<IllegalArgumentException> { upload("program.exe") }
                    assertFailsWith<IllegalArgumentException> { upload("binary.txt", byteArrayOf(0, 1)) }
                    assertFailsWith<IllegalArgumentException> { upload("fake.pdf") }
                    assertFailsWith<IllegalArgumentException> { store.upload(UploadAttachmentParams("large.pdf", "A".repeat((MAX_ATTACHMENT_BYTES + 2) / 3 * 4 + 4))) }
                    val a = upload("note.md")
                    assertFailsWith<IllegalArgumentException> { store.bytes(a.copy(name = "forged.md")) }
                } finally { home.deleteRecursively() }
            }
        }
    }
}
