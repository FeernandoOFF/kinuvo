package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.agent.*
import kinuvo.app.onboarding.*
import kinuvo.app.session.*

import kinuvo.protocol.agent.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.device.Links
import kinuvo.protocol.execution.*
import kotlinx.serialization.json.*
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class HarnessTestFixture {
    val gemini = HarnessConnectionStatus(HarnessConnection("gemini", "Gemini CLI", ExecutionConnection.Acp(listOf("gemini", "--experimental-acp"))), ExecutionReadiness(true, true))
    val acpAgent = AgentInfo(AgentId("reviewer"), "Reviewer", "external", executionKind = ExecutionKind.Acp, connectionId = "gemini", host = "Mac mini")
}

val HarnessTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { HarnessTestFixture() } asContextForEach {
        test("browser requires native agent and server support") {
            with(it) {
                val server = ServerCapabilities("server", setOf(ServerFeature.Browser))
                val native = acpAgent.copy(executionKind = ExecutionKind.Native)
                assertTrue(sessionBrowserAvailable(native, server))
                assertTrue(sessionBrowserAvailable(acpAgent, server))
                assertFalse(sessionBrowserAvailable(acpAgent.copy(executionKind = ExecutionKind.Remote), server))
                assertFalse(sessionBrowserAvailable(native, server.copy(features = emptySet())))
                assertFalse(sessionBrowserAvailable(null, server))
            }
        }

        test("new agent steps branch by where it runs") {
            with(it) {
                val s = OnboardingState(step = HarnessStep, steps = agentSteps(HarnessChoice.Kinuvo))
                assertEquals(listOf(HarnessStep, 4, 5), s.steps)
                assertEquals(4, s.moved(1).step)
                val acp = s.choose(HarnessChoice.Acp("gemini"))
                assertEquals(listOf(HarnessStep, 4), acp.steps)
                assertEquals(4, acp.moved(1).moved(1).step)
                assertEquals(listOf(HarnessStep, PickStep), s.choose(HarnessChoice.Remote("studio")).steps)
                assertEquals(HarnessStep, acp.moved(1).moved(-1).step)
                // First-run onboarding never gets the step.
                assertTrue(HarnessStep !in OnboardingSteps)
            }
        }

        test("acp command is literal argv without shell splitting") {
            with(it) {
                val form = AcpForm(name = "Codex", command = "codex-acp", args = listOf("--profile", "my work", ""))
                assertEquals(listOf("codex-acp", "--profile", "my work"), form.argv)
                assertEquals(ExecutionConnection.Acp(listOf("codex-acp", "--profile", "my work")), form.connection(listOf(gemini)).connection)
                assertEquals(listOf("Put each argument on its own row under Arguments"), form.copy(command = "codex --acp").problems(emptyList()))
                assertEquals(listOf("Use a command on the Server's PATH or an absolute path"), form.copy(command = "./bin/acp").problems(emptyList()))
                assertTrue(form.copy(command = "/opt/homebrew/bin/codex-acp").problems(emptyList()).isEmpty())
            }
        }

        test("acp form needs unique name and a usable check of what is typed") {
            with(it) {
                val form = AcpForm(name = "gemini cli", command = "gemini")
                assertEquals(listOf("Another harness is called gemini cli"), form.problems(listOf(gemini)))
                assertTrue(AcpForm.of(gemini).problems(listOf(gemini)).isEmpty())
                val ok = AcpForm(name = "Codex", command = "codex-acp")
                assertFalse(ok.saveable(listOf(gemini)))
                val signIn = ok.copy(probe = ExecutionProbe(ExecutionReadiness(true, false, "Sign in", "needs_sign_in")), probed = ok.acp)
                assertTrue(signIn.saveable(listOf(gemini)))
                assertFalse(signIn.copy(args = listOf("--x")).saveable(listOf(gemini)))
                assertFalse(signIn.copy(probe = ExecutionProbe(ExecutionReadiness(true, false, "No such file", "not_found"))).saveable(listOf(gemini)))
                assertFalse(signIn.copy(probe = ExecutionProbe(ExecutionReadiness(true, false, "v1", "incompatible"))).saveable(listOf(gemini)))
                assertEquals("codex", ok.connection(listOf(gemini)).id)
                assertEquals("gemini-2", AcpForm(name = "Gemini").connection(listOf(gemini)).id)
            }
        }

        test("native form keeps its variant, validates and needs a usable check of what is typed") {
            with(it) {
                val form = NativeForm()
                assertTrue(form.problems(emptyList()).isEmpty())
                assertEquals(ExecutionConnection.ClaudeCode("claude", null), form.typed)
                assertEquals(ExecutionConnection.ClaudeCode("claude", "haiku"), form.copy(model = " haiku ").typed)
                assertFalse(form.copy(executable = "--version").problems(emptyList()).isEmpty())
                assertFalse(form.copy(executable = "bin/claude").problems(emptyList()).isEmpty())
                assertFalse(form.copy(model = "-x").problems(emptyList()).isEmpty())
                assertFalse(form.saveable(emptyList()))
                val ok = form.copy(probe = ExecutionProbe(ExecutionReadiness(true, true)), probed = form.typed)
                assertTrue(ok.saveable(emptyList()))
                assertTrue(ok.copy(model = "opus").checked)
                assertFalse(ok.copy(executable = "/opt/claude").checked)
                assertFalse(ok.copy(probe = ExecutionProbe(ExecutionReadiness(true, false, "x", "incompatible"))).saveable(emptyList()))
                assertTrue(ok.copy(probe = ExecutionProbe(ExecutionReadiness(true, false, "x", "needs_sign_in"))).saveable(emptyList()))
                val saved = HarnessConnectionStatus(ok.connection(emptyList()), ExecutionReadiness(true, true))
                assertEquals(ExecutionKind.ClaudeCode, saved.kind)
                assertEquals(form.typed, NativeForm.of(saved).typed)
            }
        }

        test("a second CLI connection starts under a free name") {
            with(it) {
                val first = HarnessConnectionStatus(NativeForm.new(ExecutionKind.ClaudeCode, emptyList()).connection(emptyList()), ExecutionReadiness(true, true))
                assertEquals("Claude Code", first.config.name)
                assertEquals("Claude Code 2", NativeForm.new(ExecutionKind.ClaudeCode, listOf(first)).name)
                assertEquals("Codex", NativeForm.new(ExecutionKind.Codex, listOf(first)).name)
            }
        }

        test("a Codex form saves the Codex variant under its own name and command") {
            with(it) {
                val form = NativeForm(ExecutionKind.Codex)
                assertEquals("Codex", form.name)
                assertEquals(ExecutionConnection.Codex("codex", null), form.typed)
                assertEquals(ExecutionConnection.Codex("/opt/codex", "gpt-6-luna"), form.copy(executable = " /opt/codex ", model = " gpt-6-luna ").typed)
                assertFalse(form.copy(executable = "--version").problems(emptyList()).isEmpty())
                assertFalse(form.copy(probe = ExecutionProbe(ExecutionReadiness(true, true)), probed = ExecutionConnection.ClaudeCode()).checked)
                val saved = HarnessConnectionStatus(form.copy(probe = ExecutionProbe(ExecutionReadiness(true, true)), probed = form.typed).connection(emptyList()), ExecutionReadiness(true, true))
                assertEquals(ExecutionKind.Codex, saved.kind)
                assertEquals(form.typed, NativeForm.of(saved).typed)
                assertEquals(ExecutionKind.Codex, NativeForm.of(saved).kind)
                assertTrue(ExecutionKind.Codex.local && ExecutionKind.Codex.cli)
            }
        }

        test("environment is part of the checked command and survives editing") {
            with(it) {
                val form = AcpForm(name = "Codex work", command = "/usr/bin/env", args = listOf("codex-acp"),
                    environment = listOf("CODEX_HOME" to "/Users/test/.codex-work", "API_KEY" to "literal value"))
                assertTrue(form.problems(emptyList()).isEmpty())
                val checked = form.copy(probe = ExecutionProbe(ExecutionReadiness(true, true)), probed = form.acp)
                assertTrue(checked.saveable(emptyList()))
                assertFalse(checked.copy(environment = listOf("CODEX_HOME" to "/other")).checked)
                val restored = AcpForm.of(HarnessConnectionStatus(form.connection(emptyList()), ExecutionReadiness(true, true)))
                assertEquals(form.acp, restored.acp)
                assertTrue(envProblems(listOf("CODEX_HOME" to "~/.codex")).isNotEmpty())
                assertTrue(envProblems(listOf("CODEX_HOME" to "")).isNotEmpty())
                assertTrue(envProblems(listOf("KEY" to "a", "KEY" to "b")).isNotEmpty())
                assertTrue(envProblems(listOf("BAD=KEY" to "value")).isNotEmpty())
                assertFalse(envProblems(listOf("" to "secret-value")).joinToString().contains("secret-value"))
            }
        }

        test("ended sessions keep transcript and offer resume according to support") {
            with(it) {
                assertNull(SessionEnd.of(ExecutionPhase.Running, null, true))
                assertEquals(SessionEnd(false, true), SessionEnd.of(ExecutionPhase.Lost, null, true))
                assertEquals(SessionEnd(true, false), SessionEnd.of(null, CapabilityState.unavailable("Closed", "session_closed"), false))
                assertTrue(SessionEnd(false, false).blocked.contains("new Session"))
                assertTrue(SessionEnd(false, null).message("Codex", "Studio").contains("if it can"))
            }
        }

        test("readiness names the machine and offers its fix") {
            with(it) {
                val missing = readiness(CapabilityState.unavailable("gone", "not_found"), "Codex", "Mac mini", command = "codex-acp")
                assertEquals("Not found", missing.pill)
                assertEquals("No \"codex-acp\" on Mac mini. Install it there, then check again.", missing.message)
                assertEquals(listOf(ReadinessAction.CheckAgain, ReadinessAction.Edit), missing.actions)
                assertTrue("Mac mini" in readiness(CapabilityState.unavailable("x", "needs_sign_in"), "Codex", "Mac mini").message!!)
                assertEquals("Studio is offline. Ada can't reply until it's back.", readiness(CapabilityState.unavailable("x", "host_offline"), "Kinuvo", "Studio", "Ada").message)
                val lost = readiness(CapabilityState.unavailable("Start a new Session to chat.", "session_lost"), "Codex", "Mac mini", "Ada")
                assertEquals("Session ended", lost.pill)
                assertEquals("Start a new Session to chat.", lost.message)
                assertFalse("offline" in lost.message!!)
                assertTrue(lost.actions.isEmpty())
                assertEquals("Strange failure", readiness(CapabilityState.unavailable("Strange failure", "weird"), "Codex", "Mac mini").message)
                assertTrue(readiness(ExecutionReadiness(true, true).state(), "Codex", "Mac mini").ready)
                assertEquals("Not checked", readiness(ExecutionReadiness(true, false, "Not connected").state(), "Codex", "Mac mini").pill)
                assertEquals("Not on this Server", readiness(ExecutionReadiness(true, false, "No ACP", "unsupported").state(), "Codex", "Mac mini").pill)
            }
        }

        test("labels name the machine that runs the agent") {
            with(it) {
                val native = AgentInfo(AgentId("main"), "Kinuvo", "none")
                assertEquals("Kinuvo on Mac mini", runsOn(native, null, "Mac mini"))
                assertNull(railSubtitle(native, null, "Mac mini"))
                assertEquals("Gemini CLI on Mac mini", runsOn(acpAgent, listOf(gemini), "Phone"))
                assertEquals("Gemini CLI · Mac mini", railSubtitle(acpAgent, listOf(gemini), "Phone"))
                assertEquals("ACP agent on Mac mini", runsOn(acpAgent, null, "Phone"))
                assertEquals("Researcher (Studio)", remoteName("Researcher", "Studio", listOf(AgentInfo(AgentId("r"), "researcher", "none"))))
                assertEquals("Ada", remoteName("Ada", "Studio", listOf(AgentInfo(AgentId("r"), "researcher", "none"))))
            }
        }

        test("external draft saves its registration not native settings") {
            with(it) {
                val details = AgentDetails(acpAgent, AgentSettings("", "", "", "external"), "", "", managed = true, cwd = "/Users/me/app")
                val draft = AgentDraft.of(details)
                assertEquals(ExecutionKind.Acp, draft.kind)
                assertTrue(draft.problems(AgentId("reviewer"), listOf(acpAgent)).isEmpty())
                assertNull(draft.registration(details))
                val moved = draft.copy(cwd = "/Users/me/other", name = "Critic")
                assertEquals(UpdateAgentParams(AgentId("reviewer")), moved.changes(details))
                assertEquals(AgentRegistration(AgentId("reviewer"), "Critic", "gemini", cwd = "/Users/me/other"), moved.registration(details))
                assertEquals(listOf("Use an absolute path, e.g. /Users/you/project"), draft.copy(cwd = "app").problems(AgentId("reviewer"), listOf(acpAgent)))
                val native = AgentDetails(AgentInfo(AgentId("main"), "Kinuvo", "none"), AgentSettings("m", "medium", "default", "none"), "", "")
                assertNull(AgentDraft.of(native).copy(name = "Other").registration(native))
            }
        }

        test("linking needs an address a name and a code and warns about plain http") {
            with(it) {
                assertEquals(listOf("Name is required", "Address is required", "Link code is required"), LinkForm().problems(emptyList()))
                val form = LinkForm("Studio", "studio.example.com", "code")
                assertEquals("https://studio.example.com:443", form.address)
                assertTrue(form.problems(listOf(gemini)).isEmpty())
                assertFalse(form.cleartext)
                val plain = form.copy(url = "http://studio.example.com:8787")
                assertEquals("http://studio.example.com:8787", plain.address)
                assertTrue(plain.problems(emptyList()).isEmpty())
                assertTrue(plain.cleartext)
                assertFalse(form.copy(url = "http://192.168.1.20:8787").cleartext)
                assertEquals(listOf("Use the other Server's http(s) address"), form.copy(url = "ftp://studio.example.com").problems(emptyList()))
                val connection = form.connection(listOf(gemini))
                assertEquals(HarnessConnection("studio", "Studio", ExecutionConnection.Remote("studio"), "Studio"), connection)
            }
        }

        test("sharing picks agents explicitly and never relays remote ones") {
            with(it) {
                val invite = "kinuvo1:" + "a".repeat(40)
                for (pasted in listOf(invite, Links.tailcatLink(invite))) {
                    val joining = LinkForm("Studio", pasted)
                    assertEquals(invite, joining.invite)
                    assertEquals(emptyList(), joining.problems(emptyList()))
                    assertFalse(joining.cleartext)
                }
                assertNull(LinkForm("Studio", "studio.example.com", "code").invite)
                assertEquals(listOf("Name is required"), LinkForm("", invite).problems(emptyList()))
                assertEquals(listOf("Say who it's for, e.g. the other Server's name", "Pick at least one Agent"), ShareForm().problems())
                val remote = AgentInfo(AgentId("ada"), "Ada", "external", executionKind = ExecutionKind.Remote, connectionId = "studio")
                assertEquals(listOf("main", "reviewer"), shareable(listOf(AgentInfo(AgentId("main"), "Kinuvo", "none"), acpAgent, remote)).map { it.id.value })
                val s = OnboardingState().choose(HarnessChoice.Remote("studio"))
                assertEquals(AgentId("milo-here"), s.added("milo", listOf(AgentRegistration(AgentId("milo-here"), "Milo", "studio", remoteAgentId = "milo"))))
                assertNull(s.added("milo", listOf(AgentRegistration(AgentId("milo-here"), "Milo", "other", remoteAgentId = "milo"))))
                assertEquals("Not checked", readiness(CapabilityState.unavailable("x", "not_checked"), "Studio", "Studio").pill)
                assertEquals(listOf(ReadinessAction.Edit), readiness(CapabilityState.unavailable("x", "access_revoked"), "Studio", "Studio").actions)
            }
        }

        test("the servers capability leads a new agent with where it runs") {
            with(it) {
                assertTrue(ServerCapabilities("s", integrations = mapOf("Harness" to setOf("acp"))).runsHarnesses)
                assertFalse(ServerCapabilities("s", integrations = null).runsHarnesses)
                assertFalse(ServerCapabilities("s", integrations = mapOf("Exec" to setOf("host"))).runsHarnesses)
                assertFalse((null as ServerCapabilities?).runsHarnesses)
            }
        }
    }
}
