package kinuvo.plugins.executor

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class ScriptTestFixture {
    fun run(code: String, limits: Limits = Limits(), tools: List<String> = listOf("echo", "fail"), log: MutableList<String> = mutableListOf(), input: JsonElement? = null) = runBlocking {
        runScript(code, tools, Sources.system().dispatchers.default, limits, input) { name, args ->
            log += "$name $args"
            if (name == "fail") SessionEntry.ToolResult(ToolCallId(""), name, "The user denied this call.", isError = true)
            else SessionEntry.ToolResult(ToolCallId(""), name, args)
        }
    }
}

val ScriptTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ScriptTestFixture() } asContextForEach {
        test("returns values and logs") {
            with(it) {
                val r = run("console.log('hi'); return {a: 1 + 1}")
                assertNull(r.error)
                assertEquals("{\n  \"a\": 2\n}", r.value)
                assertEquals("hi\n", r.logs)
                assertEquals("text", run("return 'text'").value)
                assertNull(run("1 + 1").value)
            }
        }

        test("reads the clock without intl") {
            with(it) {
                val now = System.currentTimeMillis()
                val read = run("return Date.now()").value!!.toLong()
                assertTrue(read in now - 5_000..now + 5_000, "$read vs $now")
                assertEquals("undefined", run("return typeof Intl").value)
                assertEquals("2026-11-17", run("return new Date(input).toISOString().slice(0, 10)", input = Json.parseToJsonElement("\"2026-11-17T09:30:00+01:00\"")).value)
            }
        }

        test("passes input as a variable") {
            with(it) {
                val input = Json.parseToJsonElement("""{"hits":[{"title":"a \"quoted\" \u2028 line"},{"title":"b"}],"n":2}""")
                assertEquals("a \"quoted\" \u2028 line,b 2", run("return input.hits.map(h => h.title).join(',') + ' ' + input.n", input = input).value)
                assertEquals("undefined", run("return typeof input").value)
                assertEquals("text", run("return input", input = Json.parseToJsonElement("\"text\"")).value)
                assertEquals("[\n  1,\n  2\n]", run("return input", input = Json.parseToJsonElement("[1,2]")).value)
            }
        }

        test("bridges tool calls") {
            with(it) {
                val log = mutableListOf<String>()
                val r = run("""
                    const all = await Promise.all([1, 2, 3].map(n => tools.echo({n})))
                    const failed = await tools.fail({}).catch(e => e.message)
                    return all.map(r => r.n).join(',') + ' ' + failed
                """, log = log)
                assertEquals("1,2,3 The user denied this call.", r.value, r.error)
                assertEquals(listOf("echo {\"n\":1}", "echo {\"n\":2}", "echo {\"n\":3}", "fail {}"), log)
            }
        }

        test("uncaught tool failure fails the script") {
            with(it) {
                assertContains(assertNotNull(run("await tools.fail({}); return 'no'").error), "denied")
            }
        }

        test("only listed tools exist") {
            with(it) {
                assertEquals("[\"echo\",\"fail\"] undefined", run("return JSON.stringify(Object.keys(tools)) + ' ' + typeof tools.shell").value)
            }
        }

        test("limits tool calls") {
            with(it) {
                val log = mutableListOf<String>()
                val r = run("for (let i = 0; i < 10; i++) await tools.echo({i})", Limits(calls = 3), log = log)
                assertContains(assertNotNull(r.error), "Too many tool calls")
                assertEquals(3, log.size)
            }
        }

        test("stops runaway code") {
            with(it) {
                assertContains(assertNotNull(run("while (true) {}", Limits(timeout = 300.milliseconds)).error), "Timed out")
                assertContains(assertNotNull(run("const f = n => f(n + 1) + 1; return f(0)").error), "stack overflow")
            }
        }

        test("caps output") {
            with(it) {
                val r = run("console.log('x'.repeat(500)); return 'y'.repeat(500)", Limits(output = 100))
                assertContains(assertNotNull(r.value), "400 more characters cut")
                assertContains(r.logs, "more output cut")
            }
        }

        test("has no host access") {
            with(it) {
                for (code in listOf("return Java.type('java.lang.System').getenv()", "return load('/etc/hosts')", "return Polyglot.eval('js', '1')",
                    "return require('fs')", "return process.env", "return fetch('https://example.com')", "return await import('os')",
                    "return std.getenv('HOME')", "return os.exec(['ls'])")) {
                    assertNotNull(run(code).error, code)
                }
                assertContains(assertNotNull(run("await new Promise(() => {})").error), "never finished")
                assertContains(assertNotNull(run("syntax error here").error), "SyntaxError")
            }
        }

        test("caps errors and rejects serialization failures") {
            with(it) {
                val error = assertNotNull(run("throw 'x'.repeat(1000000)", Limits(output = 100)).error)
                assertTrue(error.length <= 100)
                assertContains(error, "characters cut")
                assertContains(assertNotNull(run("return 1n").error), "BigInt")
                assertContains(assertNotNull(run("return { toJSON() { throw new Error('serialize failed') } }").error), "serialize failed")
            }
        }

        test("bounds queued calls and arguments") {
            with(it) {
                val log = mutableListOf<String>()
                val result = run("await Promise.all(Array.from({length: 10000}, () => tools.echo({})))", Limits(calls = 3), log = log)
                assertContains(assertNotNull(result.error), "Too many tool calls")
                assertTrue(log.size <= 3)
                assertContains(assertNotNull(run("await tools.echo({x: 'x'.repeat(70000)})").error), "arguments exceed")
            }
        }

        test("memory exhaustion only stops the script") {
            with(it) {
                val result = run("const a = []; while (true) a.push(new Array(1000000).fill(1));", Limits(timeout = 15.seconds))
                assertContains(assertNotNull(result.error), "memory limit")
                val buffers = run("const a = []; while (true) a.push(new ArrayBuffer(16000000));", Limits(timeout = 15.seconds))
                assertContains(assertNotNull(buffers.error), "memory limit")
                assertEquals("still alive", run("return 'still alive'").value)
            }
        }

        test("cancellation stops executing java script") {
            with(it) {
                val started = CompletableDeferred<Unit>()
                val job = async {
                    runScript("await tools.echo({}); while (true) {}", listOf("echo"), Sources.system().dispatchers.default, Limits(timeout = 30.seconds)) { name, _ ->
                        started.complete(Unit)
                        SessionEntry.ToolResult(ToolCallId(""), name, "ok")
                    }
                }
                withTimeout(30.seconds) { started.await() }
                delay(100)
                withTimeout(5.seconds) { job.cancelAndJoin() }
                assertTrue(job.isCancelled)
            }
        }

        test("tool wait does not consume execution budget") {
            with(it) {
                val result = runScript("return await tools.echo({})", listOf("echo"), Sources.system().dispatchers.default, Limits(timeout = 2.seconds)) { name, _ ->
                    delay(2200)
                    SessionEntry.ToolResult(ToolCallId(""), name, "waited")
                }
                assertEquals("waited", result.value, result.error)
            }
        }
    }
}
