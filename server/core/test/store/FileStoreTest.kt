package kinuvo.server.store

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.exists
import kinuvo.server.plugin.readText
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.TestHome
import kinuvo.protocol.agent.AgentId
import kotlinx.io.files.Path
import kotlin.test.assertEquals

val FileStoreTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("bootstraps default agent") {
        val agent = TestHome().agent
        assertEquals("default", agent.id.value)
        assertEquals("Kinuvo", agent.name)
        assertEquals("codex", agent.config.provider)
    }

    test("clones settings but not memory", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val home = TestHome()
            home.docs.write(AgentId("default"), kinuvo.harness.AgentDoc.Memory, "- secret")
            writeAtomically(Path(home.files.skills(AgentId("default")), "notes", "SKILL.md"), "x")
            val clone = home.store.createAgent("work", home.agent)
            assertEquals("Kinuvo", clone.name)
            assertEquals("", home.docs.read(AgentId("work"), kinuvo.harness.AgentDoc.Memory))
            assertEquals("x", Path(home.files.skills(AgentId("work")), "notes", "SKILL.md").readText())
        }
    }

    test("deleting an agent deletes its files and Sessions", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val home = TestHome()
            val agent = home.store.createAgent("work")
            val session = home.store.createSession(agent.id, "instructions")
            val kept = home.store.createSession(home.agent.id, "instructions")
            home.store.deleteAgent(agent)
            assertEquals(false, home.files.agent(AgentId("work")).exists())
            assertEquals(emptyList(), home.store.sessions(agent.id))
            assertEquals(listOf(kept.id), home.store.sessions(home.agent.id).map { it.id })
            assertEquals(emptyList(), home.store.entries(agent.id, session.id))
        }
    }
}
