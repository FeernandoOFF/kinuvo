package kinuvo.harness.builtin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import ai.koog.prompt.message.MessagePart
import kinuvo.testing.harness.scriptedModel
import kinuvo.protocol.session.MessageInput
import kinuvo.protocol.session.Attachment
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.surface.SurfaceAction
import kinuvo.protocol.session.ToolCallId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.*

private class SessionMessagesTestFixture {
    val messages = SessionMessages(scriptedModel { _, _ -> emptyFlow() })
}

val SessionMessagesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SessionMessagesTestFixture() } asContextForEach {
        test("inputs are separate in history and included in model messages") {
            with(it) {
                val entry = SessionEntry.UserMessage("Summarize", inputs = listOf(MessageInput("emails", "message data")))
                val prompt = messages.prompt("", listOf(entry))
                assertEquals("Summarize\n\n<input name=\"emails\">\nmessage data\n</input>", prompt.messages.single().parts.filterIsInstance<MessagePart.Text>().single().text)
                assertEquals("Summarize", entry.text)
                assertEquals(listOf(entry), messages.entries(prompt.messages))
            }
        }

        test("context break drops compaction and activations") {
            with(it) {
                val old = listOf(SessionEntry.UserMessage("old"), SessionEntry.Activation("skill", "old skill"))
                val fresh = SessionEntry.UserMessage("fresh")
                val history = old + SessionEntry.Compaction(history = old) + SessionEntry.ContextBreak() + fresh
                assertEquals(listOf(fresh), history.activeHistory())
                assertTrue(history.activations().isEmpty())
                assertEquals(messages.prompt("", listOf(fresh)).messages, messages.prompt("", history).messages)
            }
        }

        test("a run's Context precedes the input logged with its start") {
            with(it) {
                val user = SessionEntry.UserMessage("hi")
                val context = SessionEntry.Context("system")
                val started = SessionEntry.RunStarted("r", "user", "kinuvo")
                assertEquals(listOf(context, user), listOf(started, user, context).activeHistory())
                assertEquals(listOf(context, user), listOf(started, user, SessionEntry.Details(title = "Renamed", favorite = true), context).activeHistory())
                assertEquals(listOf(context, user), listOf(started, SessionEntry.Details(title = "Renamed"), user, SessionEntry.Details(favorite = true), context).activeHistory())
            }
        }

        test("nested display entries stay out of model history") {
            with(it) {
                val parent = ToolCallId("script")
                val call = SessionEntry.ToolCall(ToolCallId("script-1"), "show_ui", "{}", parent = parent)
                val result = SessionEntry.ToolResult(call.id, call.name, "shown", parent = parent)
                val history = listOf(SessionEntry.UserMessage("show it"), call, result)
                assertEquals(listOf(history.first()), history.activeHistory())
                assertEquals(messages.messages(listOf(history.first())), messages.messages(history))
                assertEquals(emptyList(), messages.messages(listOf(SessionEntry.Compaction(history = listOf(call, result)))))
                assertEquals(listOf(history.first()).estimatedTokens(""), history.estimatedTokens(""))
            }
        }

        test("background reports remain ordinary history") {
            with(it) {
                val report = SessionEntry.ToolReport("shell", ToolCallId("call"), "done")
                val history = listOf(report, report, SessionEntry.UserMessage("continue"))
                assertEquals(history, history.activeHistory())
                assertEquals(listOf(history.last()), history.latestTurn())
                assertTrue(history.activations().isEmpty())
                assertEquals(listOf(SessionEntry.AssistantMessage("summary")), (history + SessionEntry.Compaction(history = listOf(SessionEntry.AssistantMessage("summary")))).activeHistory())
                val prompt = messages.prompt("", listOf(report))
                assertEquals("Background work from shell (call call) finished:\ndone", prompt.messages.single().parts.filterIsInstance<MessagePart.Text>().single().text)
                assertEquals(listOf(report), messages.entries(prompt.messages))
            }
        }

        test("surface action context replays into model input") {
            with(it) {
                val context = JsonObject(mapOf("name" to JsonPrimitive("Alex")))
                val action = SurfaceAction(ToolCallId("call"), "plan", "save", "submit", context, context)
                val entry = SessionEntry.UserMessage("Save plan", action = action)
                for (history in listOf(listOf(entry), listOf(entry, SessionEntry.AssistantMessage("Saved"), SessionEntry.UserMessage("Continue")))) {
                    val prompt = messages.prompt("", history)
                    val text = prompt.messages.first().parts.filterIsInstance<MessagePart.Text>().joinToString { it.text }
                    assertTrue(text.startsWith("Save plan"))
                    assertTrue("Surface action: save" in text)
                    assertTrue("surface: plan" in text)
                    assertTrue("Context: $context" in text)
                    assertEquals(entry, messages.entries(prompt.messages).first())
                }
            }
        }

        test("tool screenshots do not require an attachment reader for text only models") {
            with(it) {
                val model = scriptedModel { _, _ -> emptyFlow() }.copy(attachments = null)
                val screenshot = Attachment("image", "browser.jpg", "image/jpeg", 20)
                val result = SessionEntry.ToolResult(ToolCallId("open"), "browser_open", "LinkedIn URL is open; semantic page text", attachments = listOf(screenshot))
                val prompt = SessionMessages(model).prompt("", listOf(result))
                assertTrue(prompt.messages.flatMap { it.parts }.none { it is MessagePart.Attachment })
                val tool = prompt.messages.flatMap { it.parts }.filterIsInstance<MessagePart.Tool.Result>().single()
                assertTrue("semantic page text" in tool.output)
                assertTrue("available in the Session" in tool.output)
                assertEquals(listOf(screenshot), result.attachments)
            }
        }

        test("user video stays in the session and never reaches the model") {
            with(it) {
                val video = Attachment("1", "clip.mp4", "video/mp4", 100)
                val model = scriptedModel { _, _ -> emptyFlow() }.copy(attachments = { error("video must not be loaded") })
                val parts = SessionMessages(model).prompt("", listOf(SessionEntry.UserMessage("look", attachments = listOf(video)))).messages.flatMap { it.parts }
                assertTrue(parts.none { it is MessagePart.Attachment })
                assertTrue(parts.filterIsInstance<MessagePart.Text>().any { "clip.mp4" in it.text && "Session only" in it.text })
            }
        }

        test("large text is replaced by its path and a preview") {
            with(it) {
                val big = "x".repeat(5_000)
                val a = Attachment("1", "deck.html", "text/html", big.length, path = "/ws/.kinuvo/attachments/1-deck.html")
                val model = scriptedModel { _, _ -> emptyFlow() }.copy(attachments = { big.encodeToByteArray() })
                val text = SessionMessages(model).prompt("", listOf(SessionEntry.UserMessage("read", attachments = listOf(a))))
                    .messages.flatMap { it.parts }.filterIsInstance<MessagePart.Text>().joinToString { it.text }
                assertTrue("/ws/.kinuvo/attachments/1-deck.html" in text && "rg" in text)
                assertTrue(text.length < 2_500 && "x".repeat(2_000) in text && "x".repeat(2_001) !in text)
            }
        }

        test("staged text counts as its preview in the estimate") {
            with(it) {
                val staged = Attachment("1", "deck.html", "text/html", 1_000_000, path = "/ws/.kinuvo/attachments/1-deck.html")
                assertTrue(listOf(SessionEntry.UserMessage("read", attachments = listOf(staged))).estimatedTokens("") < 1_000)
                assertTrue(listOf(SessionEntry.UserMessage("read", attachments = listOf(staged.copy(path = null)))).estimatedTokens("") > 200_000)
            }
        }

        test("small text stays inline") {
            with(it) {
                val a = Attachment("1", "n.md", "text/markdown", 2)
                val model = scriptedModel { _, _ -> emptyFlow() }.copy(attachments = { "hi".encodeToByteArray() })
                val text = SessionMessages(model).prompt("", listOf(SessionEntry.UserMessage("read", attachments = listOf(a))))
                    .messages.flatMap { it.parts }.filterIsInstance<MessagePart.Text>().joinToString { it.text }
                assertTrue("File: n.md\nhi" in text)
            }
        }

        test("compatible endpoints skip open ai reasoning on provider switch") {
            with(it) {
                val model = scriptedModel { _, _ -> emptyFlow() }
                val history = listOf(
                    SessionEntry.Reasoning("summary", "reasoning-id", "openai-ciphertext"),
                    SessionEntry.AssistantMessage("answer"),
                    SessionEntry.UserMessage("continue"),
                )
                val compatible = SessionMessages(model.copy(replayReasoning = false)).prompt("", history)
                assertTrue(compatible.messages.flatMap { it.parts }.none { it is MessagePart.Reasoning })
                assertEquals(listOf("answer", "continue"), compatible.messages.flatMap { it.parts }.filterIsInstance<MessagePart.Text>().map { it.text })
                val openai = SessionMessages(model).prompt("", history)
                assertEquals("openai-ciphertext", openai.messages.flatMap { it.parts }.filterIsInstance<MessagePart.Reasoning>().single().encrypted)
            }
        }

        test("identical messages keep their own identity") {
            with(it) {
                val history = listOf(SessionEntry.AssistantMessage("same", "first"), SessionEntry.AssistantMessage("same", "second"))
                val prompt = messages.prompt("", history)
                assertEquals(history, messages.entries(prompt.messages))
            }
        }

        test("attachment only messages have no empty text part") {
            with(it) {
                val prompt = messages.prompt("", listOf(SessionEntry.UserMessage("", attachments = listOf(Attachment("f", "f.png", "image/png", 1)))))
                assertTrue(prompt.messages.single().parts.none { it is MessagePart.Text })
            }
        }

        test("image ids are listed only with image generation") {
            with(it) {
                val model = scriptedModel { _, _ -> emptyFlow() }.copy(attachments = { byteArrayOf(1) })
                val history = listOf(SessionEntry.UserMessage("Edit", attachments = listOf(Attachment("f", "f.png", "image/png", 1))))
                fun text(references: Boolean) = SessionMessages(model, references).prompt("", history).messages.single().parts.filterIsInstance<MessagePart.Text>().joinToString { it.text }
                assertEquals("Edit", text(false))
                assertEquals("Edit\n\n$IMAGE_REFERENCES\nf: f.png", text(true))
            }
        }

        test("text attachments are text on every replay") {
            with(it) {
                val model = scriptedModel { _, _ -> emptyFlow() }.copy(attachments = { "marker42".encodeToByteArray() })
                val converter = SessionMessages(model)
                val history = listOf(SessionEntry.UserMessage("Read this", attachments = listOf(
                    Attachment("text", "note.md", "text/plain", 8),
                    Attachment("json", "data.json", "application/json", 8),
                )))
                for (entries in listOf(history, history + SessionEntry.AssistantMessage("ok") + SessionEntry.UserMessage("Read it again"))) {
                    val parts = converter.prompt("", entries).messages.first().parts
                    assertTrue(parts.all { it is MessagePart.Text })
                    assertEquals("Read this\n\nFile: note.md\nmarker42\n\n\n\nFile: data.json\nmarker42\n\n", parts.joinToString("") { (it as MessagePart.Text).text })
                }
            }
        }
    }
}
