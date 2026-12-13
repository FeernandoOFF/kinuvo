package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessVerdict
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.session.SessionId
import kinuvo.server.tools.ToolScope
import kotlin.test.assertEquals
import kotlin.test.assertIs

val PolicyTest by testSuite {
    testFixture { TestHome() } asContextForEach {
        fun TestHome.policy(tolerance: Tolerance, scope: ToolScope = ToolScope.All, session: SessionTrust.Scope? = null) =
            Policy(agent, trustRules, tolerance, session, scope)

        test("an external call runs only under full tolerance") {
            with(it) {
                val call = HarnessToolCall("Edit file", null)
                assertEquals(
                    mapOf(Tolerance.Strict to false, Tolerance.Default to false, Tolerance.Relaxed to false, Tolerance.Full to true),
                    Tolerance.entries.associateWith { t -> policy(t).decide(call) == Verdict.Run },
                )
                assertEquals(emptyList(), assertIs<Verdict.Ask>(policy(Tolerance.Relaxed).decide(call)).trustKeys)
            }
        }

        test("a Deny rule refuses an external shell command even under full tolerance") {
            with(it) {
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("git push *"))) }
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", "git push origin main")))
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Run", "git status")))
            }
        }

        test("a Server Deny rule and a built-in block refuse external commands") {
            with(it) {
                trustRules.updateServer { r -> r.copy(deny = DenyRules(shell = listOf("curl *"))) }
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", "curl https://example.com")))
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", "rm -rf ~/")))
            }
        }

        test("trust rules never lift an external call") {
            with(it) {
                val session = SessionTrust().scope(SessionId("s"))
                trustRules.update(agent.id) { r -> r.copy(shell = listOf("ls"), trusted = listOf("Edit")) }
                session.update { r -> r.copy(shell = listOf("ls")) }
                assertIs<Verdict.Ask>(policy(Tolerance.Relaxed, session = session).decide(HarnessToolCall("Edit", "ls -la")))
            }
        }

        test("a narrowed scope refuses an external call and a ceiling caps it") {
            with(it) {
                val call = HarnessToolCall("Run", "ls")
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.only("web_search")).decide(call))
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.All.child(ToolScope.only("web_search"))).decide(call))
                assertIs<Verdict.Ask>(policy(Tolerance.Full, ToolScope(ceiling = Tolerance.Relaxed)).decide(call))
            }
        }

        test("an external command that can't be checked never runs unasked") {
            with(it) {
                for (call in listOf(HarnessToolCall("Run", null, executes = true), HarnessToolCall("Run", "bash -lc 'git push origin main'"), HarnessToolCall("Run", "\$GIT push origin main")))
                    assertIs<Verdict.Ask>(policy(Tolerance.Full).decide(call), call.toString())
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("git push *"))) }
                for (call in listOf(HarnessToolCall("Run", null, executes = true), HarnessToolCall("Run", "bash -lc 'git push origin main'"), HarnessToolCall("Run", "eval \"git push origin main\"")))
                    assertIs<Verdict.Block>(policy(Tolerance.Full).decide(call), call.toString())
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Run", "git status")))
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Edit file")))
            }
        }

        test("verdicts map to harness verdicts") {
            with(it) {
                assertEquals(HarnessVerdict.Allow, Verdict.Run.toHarness())
                assertEquals(HarnessVerdict.Deny("no"), Verdict.Block("no").toHarness())
                assertEquals(HarnessVerdict.Ask, policy(Tolerance.Default).decide(HarnessToolCall("Run")).toHarness())
            }
        }
    }
}
