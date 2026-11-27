package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.artifacts.*
import kinuvo.protocol.artifact.ArtifactInfo
import kinuvo.protocol.agent.AgentId
import kotlin.test.*

private class ArtifactKindTestFixture {
    fun info(type: String) = ArtifactInfo("a", "A", type, AgentId("main"), null, 0, 0)
}

val ArtifactKindTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ArtifactKindTestFixture() } asContextForEach {
        test("editor tabs follow the type") {
            with(it) {
                assertEquals(listOf(EditorTab.Visual, EditorTab.Source, EditorTab.Preview), info("html").editorTabs(wide = false, visual = true))
                assertEquals(listOf(EditorTab.Source), info("html").editorTabs(wide = true, visual = false))
                assertEquals(listOf(EditorTab.Source, EditorTab.Preview), info("svg").editorTabs(wide = false, visual = true))
                assertEquals(listOf(EditorTab.Source, EditorTab.Preview), info("md").editorTabs(wide = false, visual = true))
                assertEquals(listOf(EditorTab.Source), info("csv").editorTabs(wide = false, visual = true))
            }
        }

        test("a folder edits its entry page as source only") {
            with(it) {
                val folder = info("html").copy(bundle = true)
                assertEquals(listOf(EditorTab.Source, EditorTab.Preview), folder.editorTabs(wide = false, visual = true))
                assertEquals(listOf(EditorTab.Source), folder.editorTabs(wide = true, visual = true))
            }
        }

        test("only svg is wrapped as a page") {
            with(it) {
                assertEquals("<html><body style=\"margin:0\"><svg/></body></html>", info("svg").page("<svg/>"))
                assertEquals("<p>a</p>", info("html").page("<p>a</p>"))
            }
        }

        test("designs edit as source only") {
            with(it) {
                assertEquals(listOf(EditorTab.Source), info("design").editorTabs(wide = false, visual = true))
                assertEquals(listOf(EditorTab.Source), info("design").editorTabs(wide = true, visual = true))
                assertTrue(info("design").isDesign)
                assertFalse(info("design").web)
                assertFalse(info("json").isDesign)
            }
        }

        test("design of decodes or returns null") {
            with(it) {
                assertEquals(listOf("a"), designOf("""{"artboards":[{"id":"a","html":"<p/>"}]}""")?.artboards?.map { it.id })
                assertEquals(390, designOf("""{"artboards":[{"id":"a","html":"x"}]}""")?.artboards?.single()?.width)
                assertNull(designOf("{"))
            }
        }
    }
}
