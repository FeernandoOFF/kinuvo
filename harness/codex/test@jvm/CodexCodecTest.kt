package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun lines(framer: JsonlFramer) = generateSequence { framer.poll() }.toList()

val CodexCodecTest by testSuite {
    test("a chunk can hold several lines, and a line can span chunks down to single bytes") {
        val framer = JsonlFramer(1024)
        framer.feed("""{"a":1}""".encodeToByteArray() + "\n{\"b\":".encodeToByteArray())
        assertEquals(listOf("""{"a":1}"""), lines(framer))
        "2}\r\n{\"c\":3}\n".encodeToByteArray().forEach { framer.feed(byteArrayOf(it)) }
        assertEquals(listOf("""{"b":2}""", """{"c":3}"""), lines(framer))
    }

    test("a multi-byte character split across chunks is decoded whole") {
        val bytes = "{\"t\":\"héllo €\"}\n".encodeToByteArray()
        val framer = JsonlFramer(1024)
        framer.feed(bytes, 0, 9)
        assertNull(framer.poll())
        framer.feed(bytes, 9)
        assertEquals("{\"t\":\"héllo €\"}", framer.poll())
    }

    test("an unterminated tail is not a line") {
        val framer = JsonlFramer(1024)
        framer.feed("""{"a":1}""".encodeToByteArray())
        assertNull(framer.poll())
    }

    test("a line over the limit is refused, one at the limit is not") {
        val framer = JsonlFramer(8)
        framer.feed("12345678\n".encodeToByteArray())
        assertEquals(listOf("12345678"), lines(framer))
        assertFailsWith<CodexProtocolException> { framer.feed("123456789".encodeToByteArray()) }
    }

    test("responses keep their id type, and an integer id is not the string with the same digits") {
        val numeric = assertIs<IncomingFrame.Response>(decodeFrame("""{"id":0,"result":{"ok":true}}"""))
        val text = assertIs<IncomingFrame.Response>(decodeFrame("""{"id":"0","result":{}}"""))
        assertEquals(RpcId.Num(0), numeric.id)
        assertEquals(RpcId.Str("0"), text.id)
        assertTrue(RpcId.Num(0) != RpcId.Str("0"))
    }

    test("an error response carries its code and message") {
        val error = assertIs<IncomingFrame.Response>(decodeFrame("""{"id":3,"error":{"code":-32600,"message":"bad"}}""")).result.exceptionOrNull()
        assertEquals(-32600, assertIs<CodexRpcError>(error).code)
        assertEquals("bad", error.message)
    }

    test("requests and notifications are told apart by their id") {
        val request = assertIs<IncomingFrame.Request>(decodeFrame(COMMAND_APPROVAL))
        assertEquals(RpcId.Num(0), request.id)
        assertEquals("item/commandExecution/requestApproval", request.method)
        assertEquals(RpcId.Str("p-7"), assertIs<IncomingFrame.Request>(decodeFrame(FILE_APPROVAL)).id)
        assertEquals("initialized", assertIs<IncomingFrame.Notification>(decodeFrame("""{"method":"initialized"}""")).method)
        assertEquals(IncomingFrame.Ignored, decodeFrame("""{"id":null,"error":{"code":-32700,"message":"parse"}}"""))
    }

    test("malformed frames are protocol failures") {
        for (bad in listOf("nope", "[1]", "{}", """{"id":true,"result":{}}""", """{"id":1.5,"result":{}}""", """{"id":1}""", """{"method":"x","id":[]}""")) {
            assertFailsWith<CodexProtocolException>(bad) { decodeFrame(bad) }
        }
    }

    test("frames are encoded without a jsonrpc member") {
        assertEquals("""{"id":4,"method":"turn/interrupt","params":{"a":1}}""", encodeRequest(4, "turn/interrupt", json("""{"a":1}""")))
        assertEquals("""{"method":"initialized","params":{}}""", encodeNotification("initialized", json("{}")))
        assertEquals("""{"id":"p-7","result":{"decision":"accept"}}""", encodeResult(RpcId.Str("p-7"), json("""{"decision":"accept"}""")))
        assertEquals("""{"id":0,"error":{"code":-32601,"message":"no"}}""", encodeError(RpcId.Num(0), METHOD_NOT_FOUND, "no"))
        assertEquals(JsonPrimitive(7), RpcId.Num(7).toJson())
    }

    test("supported notifications are decoded and tolerate unknown fields, the rest are ignored") {
        val delta = decodeNotification("item/agentMessage/delta", json("""{"threadId":"t","turnId":"u","itemId":"i","delta":"x","future":1}"""))
        assertEquals("x", assertIs<CodexNotification.AgentMessageDelta>(delta).value.delta)
        val item = assertIs<CodexNotification.ItemStarted>(decodeNotification("item/started", json("""{"threadId":"t","turnId":"u","startedAtMs":1,"item":{"type":"futureItem","id":"i","novel":[1]}}""")))
        assertEquals("futureItem", item.value.item.type)
        assertNull(decodeNotification("codex/event/agent_message", json("{}")))
        assertNull(decodeNotification("hook/started", null))
        assertFailsWith<CodexProtocolException> { decodeNotification("turn/completed", json("""{"threadId":"t"}""")) }
    }

    test("approval requests are decoded; legacy and other server requests are unsupported") {
        val command = assertIs<CodexServerRequest.CommandApproval>(decodeServerRequest("item/commandExecution/requestApproval", json(COMMAND_APPROVAL).getValue("params"))).value
        assertEquals("/bin/zsh -c 'cat a.txt'", command.command)
        assertEquals(2, command.availableDecisions?.size)
        val patch = assertIs<CodexServerRequest.FileChangeApproval>(decodeServerRequest("item/fileChange/requestApproval", json(FILE_APPROVAL).getValue("params"))).value
        assertEquals("i2", patch.itemId)
        assertEquals("/work", assertIs<CodexServerRequest.FileChangeApproval>(decodeServerRequest("item/fileChange/requestApproval", json(FILE_APPROVAL_WITH_ROOT).getValue("params"))).value.grantRoot)
        for (method in listOf("execCommandApproval", "applyPatchApproval", "item/permissions/requestApproval", "item/tool/requestUserInput", "mcpServer/elicitation/request", "item/tool/call", "account/chatgptAuthTokens/refresh", "attestation/generate", "who/knows")) {
            assertEquals(CodexServerRequest.Unsupported(method), decodeServerRequest(method, null))
        }
        assertFailsWith<CodexProtocolException> { decodeServerRequest("item/fileChange/requestApproval", null) }
    }

    test("only one-time decisions can be sent") {
        assertEquals(listOf("accept", "decline", "cancel"), ApprovalDecision.entries.map { it.wire })
    }

    test("versions parse from the CLI and user agent, and 0.178 to 0.180 are supported") {
        assertEquals(CodexVersion(0, 178, 0), CodexVersion.parse("codex-cli 0.178.0"))
        assertEquals(CodexVersion(0, 178, 3), CodexVersion.parse("fake/0.178.3 (Mac OS 27.0.1; arm64)"))
        assertTrue(CodexVersion(0, 178, 9).supported)
        assertTrue(CodexVersion(0, 180, 2).supported)
        assertTrue(!CodexVersion(0, 177, 9).supported && !CodexVersion(0, 181, 0).supported && !CodexVersion(1, 178, 0).supported)
        assertNull(CodexVersion.parse("codex-cli dev"))
    }

    test("the launch is app-server over stdio with strict config, and an executable is required") {
        assertEquals(listOf("/opt/codex", "app-server", "--stdio", "--strict-config"), CodexLaunchOptions("/opt/codex").argv())
        assertFailsWith<IllegalArgumentException> { CodexLaunchOptions(" ") }
    }

    test("secrets, emails and home directories are redacted") {
        val text = """Authorization: Bearer abc.def.ghi
            |{"refresh_token":"r-123","access_token": "a-456"}
            |token=xyz sk-abcdefgh12345 eyJhbGciOiJI.eyJzdWIiOiIx.sig-nature
            |mail me@example.com in /Users/someone/project and /home/dev/.codex and C:\Users\Dev\x
            |ordinary line""".trimMargin()
        val redacted = redactSecrets(text)
        for (secret in listOf("abc.def.ghi", "r-123", "a-456", "xyz", "sk-abcdefgh", "eyJhbGci", "me@example.com", "someone", "/home/dev", "Dev\\x")) {
            assertTrue(secret !in redacted, "$secret in $redacted")
        }
        assertTrue("ordinary line" in redacted && "~/project" in redacted)
    }

    test("account/read needs a sign-in only without an account while OpenAI auth is required") {
        fun read(text: String) = CodexJson.decodeFromString(AccountReadResponse.serializer(), text)
        assertTrue(read("""{"account":null,"requiresOpenaiAuth":true}""").needsSignIn)
        assertTrue(!read("""{"account":{"type":"apiKey"},"requiresOpenaiAuth":true}""").needsSignIn)
        assertTrue(!read("""{"account":null,"requiresOpenaiAuth":false}""").needsSignIn)
    }

    test("header-style and hyphenated names are redacted whatever their case") {
        val text = """chatgpt-account-id: acct-123
            |X-API-Key: k-111
            |api-key=k-222
            |Cookie: sid=c-333; theme=dark
            |SET-COOKIE: sid=c-444; Path=/; HttpOnly
            |Authorization: Basic dXNlcjpwYXNz
            |proxy-authorization: Bearer p-555
            |{"x-api-key":"k-666","Chatgpt-Account-Id":"acct-777"}
            |content-type: application/json""".trimMargin()
        val redacted = redactSecrets(text)
        for (secret in listOf("acct-123", "k-111", "k-222", "c-333", "theme=dark", "c-444", "HttpOnly", "dXNlcjpwYXNz", "p-555", "k-666", "acct-777")) {
            assertTrue(secret !in redacted, "$secret in $redacted")
        }
        assertTrue("content-type: application/json" in redacted)
    }
}
