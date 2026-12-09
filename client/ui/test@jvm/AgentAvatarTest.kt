package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import com.composables.ui.theme.backgroundColor
import kinuvo.ui.design.color
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.execution.ExecutionKind
import kinuvo.protocol.execution.ExecutionReadiness
import kinuvo.protocol.agent.AgentId
import kinuvo.ui.agent.AgentAvatar
import kinuvo.ui.design.KinuvoTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import javax.swing.SwingUtilities
import kotlin.test.*

val AgentAvatarTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("external origins remain visible when ready and describe unavailable harnesses") {
        SwingUtilities.invokeAndWait {
            val agents = listOf(
                AgentInfo(AgentId("native"), "Native", "native"),
                AgentInfo(AgentId("acp"), "ACP", "external", executionKind = ExecutionKind.Acp),
                AgentInfo(AgentId("remote"), "Remote", "external", executionKind = ExecutionKind.Remote),
                AgentInfo(AgentId("offline"), "Offline", "external", executionKind = ExecutionKind.Acp,
                    readiness = ExecutionReadiness(true, false, "Command missing", "not_found")),
            )
            ImageComposeScene(240, 64, Density(1f), content = {
                KinuvoTheme(dark = true) {
                    Row(Modifier.fillMaxSize().background(color(backgroundColor)), horizontalArrangement = Arrangement.spacedBy(16.dp)) { agents.forEach { AgentAvatar(it, 40.dp) } }
                }
            }).use { scene ->
                repeat(5) { scene.render(it * 500_000_000L) }
                val image = scene.render(3_000_000_000L)
                fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
                val nodes = scene.semanticsOwners.flatMap { flatten(it.unmergedRootSemanticsNode) }
                val badges = nodes.filter { it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text in setOf("External harness", "Remote Server") } == true }
                assertEquals(3, badges.size)
                assertEquals(2, badges.count { it.config[SemanticsProperties.ContentDescription] == listOf("External harness") })
                assertEquals(1, badges.count { it.config[SemanticsProperties.ContentDescription] == listOf("Remote Server") })
                assertTrue(badges.all { it.boundsInRoot.top >= 24f })
                assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.StateDescription) == "Command missing" })
                File("build/screens").mkdirs()
                File("build/screens/agent-origin-badges.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            }
        }
    }
}
