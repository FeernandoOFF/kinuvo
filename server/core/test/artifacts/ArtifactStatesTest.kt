package kinuvo.server.artifacts

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.artifact.ArtifactState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class ArtifactStatesTestFixture {
    val states = ArtifactStates()
    val presenter = Any()
    val audience = Any()
    val seen = mutableMapOf<Any, MutableList<ArtifactState>>()

    fun watch(who: Any, id: String = "deck") = states.watch(id, who) { seen.getOrPut(who) { mutableListOf() } += it }
    fun slide(h: Int) = buildJsonObject { put("indexh", h) }
}

val ArtifactStatesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ArtifactStatesTestFixture() } asContextForEach {
        test("set replaces and get returns the latest") {
            with(it) {
                assertNull(states.get("deck"))
                watch(presenter)
                states.set("deck", presenter, slide(1))
                states.set("deck", presenter, slide(2))
                assertEquals(slide(2), states.get("deck"))
                assertNull(states.get("other"))
            }
        }

        test("other watchers get each change in order and the setter none") {
            with(it) {
                watch(presenter)
                watch(audience)
                states.set("deck", presenter, slide(1))
                states.set("deck", presenter, slide(2))
                assertEquals<List<ArtifactState>?>(listOf(ArtifactState("deck", slide(1)), ArtifactState("deck", slide(2))), seen[audience])
                assertNull(seen[presenter])
            }
        }

        test("a late watcher starts from the latest state") {
            with(it) {
                watch(presenter)
                states.set("deck", presenter, slide(4))
                assertEquals(slide(4), watch(audience))
                assertNull(seen[audience])
            }
        }

        test("state is per artifact") {
            with(it) {
                watch(presenter, "a")
                watch(audience, "b")
                states.set("a", presenter, slide(1))
                assertNull(seen[audience])
                assertNull(states.get("b"))
            }
        }

        test("unwatching and disconnecting stop delivery") {
            with(it) {
                watch(presenter)
                watch(audience)
                states.unwatch("deck", audience)
                states.set("deck", presenter, slide(1))
                assertNull(seen[audience])
                assertFalse(states.watching("deck", audience))

                val other = Any()
                watch(other)
                watch(other, "second")
                states.disconnect(other)
                assertFalse(states.watching("deck", other) || states.watching("second", other))
                states.set("deck", presenter, slide(2))
                assertNull(seen[other])
                assertTrue(states.watching("deck", presenter))
            }
        }

        test("a failing watcher does not stop the others") {
            with(it) {
                val broken = Any()
                states.watch("deck", broken) { error("closed") }
                watch(audience)
                watch(presenter)
                states.set("deck", presenter, slide(1))
                assertEquals(1, seen[audience]?.size)
            }
        }

        test("a watcher may unwatch while being delivered") {
            with(it) {
                states.watch("deck", audience) { states.disconnect(audience) }
                watch(presenter)
                states.set("deck", presenter, slide(1))
                assertFalse(states.watching("deck", audience))
            }
        }

        test("clear forgets state and watchers") {
            with(it) {
                watch(presenter)
                states.set("deck", audience, slide(1))
                states.clear("deck")
                assertNull(states.get("deck"))
                assertFalse(states.watching("deck", presenter))
            }
        }

        test("oversized state is refused") {
            with(it) {
                val big = JsonArray(List(ArtifactStates.MAX_CHARS) { JsonPrimitive(1) })
                assertFailsWith<IllegalArgumentException> { states.set("deck", presenter, big) }
                assertNull(states.get("deck"))
            }
        }
    }
}
