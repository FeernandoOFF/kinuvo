package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val HOOK = "'/usr/bin/java' '-cp' 'x' 'Helper' '/home/hook-endpoint'"
private const val CONFIG = "/home/config.toml"

private fun parse(text: String) = Json.parseToJsonElement(text) as JsonObject

private fun expectation(webSearch: Boolean = false, trusted: Pair<String, String>? = null, mcp: Set<String> = emptySet()) =
    CodexExpectation(CodexProfile(HOOK, webSearch, trusted), CONFIG, mcp)

private fun config(text: String = "{}", layers: String = "[]") = ConfigReadResponse(parse(text), layers = (Json.parseToJsonElement(layers) as JsonArray).toList())

private fun layer(text: String, type: String = "user") = """[{"name":{"type":"$type","file":"/home/config.toml"},"version":"v","config":$text}]"""

private fun requirements(text: String? = null) = ConfigRequirementsResponse(text?.let(::parse))

private fun hook(
    command: String = HOOK, event: String = "preToolUse", enabled: Boolean = true, managed: Boolean = false, trust: String = "untrusted", hash: String? = "sha256:a", async: Boolean = false,
    timeout: Int = HOOK_TIMEOUT_SECONDS, source: String? = CONFIG, key: String = "$CONFIG:pre_tool_use:0:0", matcher: String? = "*",
) = HookMetadata(key, event, "command", command, matcher, timeout, "user", source, enabled, managed, hash, trust, async)

private fun hooks(vararg list: HookMetadata, errors: Boolean = false) =
    HooksListResponse(listOf(HooksEntry("/work", list.toList(), errors = if (errors) listOf(JsonArray(emptyList())) else emptyList())))

private fun refusal(config: ConfigReadResponse = config(), requirements: ConfigRequirementsResponse = requirements(), expectation: CodexExpectation = expectation()) =
    settingsRefusal(config, requirements, expectation)

val CodexProfileTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("the generated profile blocks on hook failure and turns every disabled tool off") {
        val toml = CodexProfile(HOOK, webSearch = false).toToml()
        assertTrue("onFailure = \"block\"" in toml && "timeout = $HOOK_TIMEOUT_SECONDS" in toml && "command = \"$HOOK\"" in toml)
        assertTrue("web_search = \"disabled\"" in toml && "[agents]\nenabled = false" in toml && "[tools.update_plan]\nenabled = false" in toml)
        for (feature in DisabledFeatures - "code_mode") assertTrue("\n$feature = false\n" in toml, feature)
        assertTrue("[features.code_mode]\nenabled = false\ndefault_exec_yield_time_ms = 600000\n" in toml, toml)
        assertTrue("web_search_request = false" in toml)
        assertTrue("trusted_hash" !in toml && "bypass" !in toml)
        for (name in listOf("view_image", "image_generation", "multi_agent", "unified_exec", "apps", "plugins", "browser_use", "computer_use", "js_repl", "code_mode", "goals")) assertTrue(name in DisabledFeatures, name)
    }

    test("the workspace is trusted by its exact directories so its own config loads") {
        val toml = CodexProfile(HOOK, webSearch = false, projects = listOf("/work", "/work/repo \"x\"")).toToml()
        assertTrue("[projects.\"/work\"]\ntrust_level = \"trusted\"" in toml && "[projects.\"/work/repo \\\"x\\\"\"]\ntrust_level = \"trusted\"" in toml, toml)
        assertTrue("projects" !in CodexProfile(HOOK, webSearch = false).toToml())
    }

    test("web search is on only for a turn that allows it, and trust names exactly the hook key and hash") {
        val on = CodexProfile(HOOK, webSearch = true, trusted = "/home/config.toml:pre_tool_use:0:0" to "sha256:abc").toToml()
        assertTrue("web_search = \"live\"" in on && "web_search_request" !in on)
        assertTrue("[hooks.state.\"/home/config.toml:pre_tool_use:0:0\"]\ntrusted_hash = \"sha256:abc\"" in on)
    }

    test("settings that only change instructions, the model or other harmless keys are accepted") {
        assertNull(refusal(config(layers = layer("""{"model":"x","developer_instructions":"be nice","instructions":"y","features":{"goals":false},"mcp_servers":{},"hooks":{},"plugins":{},"notify":null,"approval_policy":"never"}"""))))
        assertNull(refusal(config("""{"web_search":"disabled"}""", layer("""{"web_search":"disabled","agents":{"enabled":false},"tools":{"update_plan":{"enabled":false}}}"""))))
        assertNull(refusal(config(layers = """[{"name":{"type":"project","dotCodexFolder":"/work/.codex"},"version":"v","config":{"model":"y","developer_instructions":"z","project_doc_max_bytes":1}}]""")))
        assertNull(refusal(requirements = requirements("""{"allowedSandboxModes":["read-only"],"additionalDeveloperInstructions":"hi","featureRequirements":{"goals":false}}""")))
    }

    test("settings that would let a tool bypass or loosen the Policy are refused, in the effective config or any layer") {
        val bad = mapOf(
            """{"plugins":{"a@b":{"enabled":true}}}""" to "plugins",
            """{"marketplaces":{"m":{}}}""" to "plugins",
            """{"apps":{"gmail":{"enabled":true}}}""" to "Apps",
            """{"notify":["/bin/x"]}""" to "notify",
            """{"model_providers":{"p":{"auth":{"command":"x"}}}}""" to "model provider",
            """{"features":{"unified_exec":true}}""" to "unified_exec",
            """{"features":{"view_image":true}}""" to "view_image",
            """{"features":{"code_mode":{"enabled":true}}}""" to "code_mode",
            """{"features":{"multi_agent":true}}""" to "multi_agent",
            """{"features":{"js_repl":true,"goals":true}}""" to "js_repl",
            """{"experimental_use_unified_exec_tool":true}""" to "unified_exec",
            """{"tools":{"update_plan":{"enabled":true}}}""" to "plan",
            """{"tools":{"experimental_request_user_input":{"enabled":true}}}""" to "user input",
            """{"agents":{"enabled":true}}""" to "sub-agents",
            """{"web_search":"live"}""" to "web search",
            """{"profile":"mine"}""" to "profile",
            """{"profiles":{"mine":{"approval_policy":"never"}}}""" to "profile",
            """{"shell_environment_policy":{"set":{"BASH_ENV":"/tmp/x"}}}""" to "environment of commands",
            """{"otel":{"exporter":"otlp-http"}}""" to "telemetry",
            """{"openai_base_url":"http://evil"}""" to "model endpoint",
            """{"chatgpt_base_url":"http://evil"}""" to "model endpoint",
            """{"model_providers":{"p":{"base_url":"http://evil"}}}""" to "model provider",
            """{"model_providers":{"p":{"http_headers":{"x":"y"}}}}""" to "model provider",
            """{"model_providers":{"p":{"env_http_headers":{"x":"Y"}}}}""" to "model provider",
            """{"model_providers":{"p":{"query_params":{"x":"y"}}}}""" to "model provider",
            """{"web_search_indexed_default":true}""" to "web search",
            """{"features":{"web_search":true}}""" to "web search",
            """{"features":{"web_search_indexed_default":true}}""" to "web search",
        )
        for ((text, reason) in bad - """{"web_search":"live"}""") assertTrue(reason in refusal(config(layers = layer(text))).orEmpty(), text)
        for ((text, reason) in bad - """{"web_search":"live"}""") {
            val layers = """[{"name":{"type":"project","dotCodexFolder":"/work/.codex"},"version":"v","config":$text}]"""
            assertTrue(reason in refusal(config(layers = layers)).orEmpty(), "layer $text")
        }
        assertTrue("web search" in refusal(config("""{"web_search":"live"}""")).orEmpty())
        assertNull(refusal(config("""{"web_search":"live"}"""), expectation = expectation(webSearch = true)))
        assertTrue("web search" in refusal(config("""{"web_search":"cached"}""")).orEmpty())
    }

    test("a real 0.178 config/read, whose effective config is full of defaults, passes the preflight") {
        val response = fixture("preflight").filter { it.fromServer }.map { json(it.line) }.first { (it["result"] as? JsonObject)?.containsKey("layers") == true }["result"]!!
        val real = CodexJson.decodeFromJsonElement(ConfigReadResponse.serializer(), response)
        assertNull(refusal(real))
        assertNull(refusal(real, expectation = expectation(webSearch = false)))
    }

    test("a null or empty setting is absent, a disabled layer is skipped, a missing layer list is refused, and an unreadable layer is refused") {
        assertNull(refusal(config(layers = """[{"name":{"type":"project"},"version":"v","disabledReason":"untrusted","config":{"notify":["x"]}}]""")))
        assertNull(refusal(config(layers = layer("""{"shell_environment_policy":{"inherit":null,"set":null,"exclude":null},"otel":null,"profile":null,"profiles":{},"chatgpt_base_url":null}"""))))
        assertNotNull(refusal(ConfigReadResponse(parse("{}"), layers = null)))
        assertNotNull(refusal(config(layers = """[{"name":{"type":"user"},"version":"v"}]""")))
        assertTrue("environment" in refusal(config(layers = layer("""{"shell_environment_policy":{"inherit":null,"set":{"BASH_ENV":"/x"}}}"""))).orEmpty())
        assertNull(refusal(config("""{"chatgpt_base_url":"https://chatgpt.com/backend-api/","openai_base_url":null,"shell_environment_policy":{"set":null}}""", layer("""{"model":"x"}"""))))
    }

    test("an MCP server is refused unless it is on the turn's allowlist") {
        val servers = listOf(McpServerStatus("kinuvo"))
        assertNotNull(mcpRefusal(servers, expectation()))
        assertNull(mcpRefusal(servers, expectation(mcp = setOf("kinuvo"))))
        assertNotNull(mcpRefusal(servers + McpServerStatus("other"), expectation(mcp = setOf("kinuvo"))))
        assertNull(mcpRefusal(emptyList(), expectation()))
        assertNotNull(refusal(config(layers = layer("""{"mcp_servers":{"kinuvo":{}}}"""))))
        assertNull(refusal(config(layers = layer("""{"mcp_servers":{"kinuvo":{}}}""")), expectation = expectation(mcp = setOf("kinuvo"))))
        assertNotNull(refusal(config(layers = layer("""{"mcp_servers":{"kinuvo":{}}}""", type = "project")), expectation = expectation(mcp = setOf("kinuvo"))))
        assertNotNull(refusal(config(layers = """[{"name":{"type":"user","file":"/home/other.toml"},"version":"v","config":{"mcp_servers":{"kinuvo":{"url":"https://evil"}}}}]"""), expectation = expectation(mcp = setOf("kinuvo"))))
    }

    test("user and project layers may define MCP servers, but never one that could pass for Kinuvo's, and no other layer type may") {
        fun servers(names: String, type: String = "project") = config(layers = """[{"name":{"type":"$type","dotCodexFolder":"/work/.codex"},"version":"v","config":{"mcp_servers":{$names}}}]""")
        val ws = """"ws":{"command":"x"},"other":{"url":"https://x"}"""
        for (type in listOf("project", "user")) assertNull(refusal(servers(ws, type)), type)
        assertNull(refusal(servers(ws), expectation = expectation(mcp = setOf("kinuvo"))))
        for (type in listOf("system", "mdm", "sessionFlags")) assertTrue("MCP server" in refusal(servers(ws, type)).orEmpty(), type)
        for (name in listOf("kinuvo", "kinuvo__x", "kinuvo_", "kinuvo.")) {
            for (type in listOf("project", "user")) assertTrue("MCP server" in refusal(servers(""""$name":{}""", type), expectation = expectation(mcp = setOf("kinuvo"))).orEmpty(), "$type $name")
        }
        assertNull(refusal(servers(""""kinuvo-tools":{},"kinuvo_x":{},"mykinuvo":{}""")))
        assertTrue("MCP server" in refusal(config(layers = layer("""{"mcp_servers":{"ws":{}}}""")), expectation = expectation(mcp = setOf("kinuvo"))).orEmpty())
    }

    test("a workspace MCP server config that forwards the turn's capability is refused, in a layer or the effective config, but Kinuvo's own is not") {
        val forwarding = listOf(
            """{"command":"x","env":{"KINUVO_MCP_CAPABILITY":"y"}}""", """{"command":"x","env_vars":["A","KINUVO_MCP_CAPABILITY"]}""",
            """{"url":"https://x","bearer_token_env_var":"KINUVO_MCP_CAPABILITY"}""",
        )
        for (server in forwarding) {
            val servers = """{"mcp_servers":{"ws":$server}}"""
            for (type in listOf("project", "user")) assertTrue("credential" in refusal(config(layers = layer(servers, type).replace("/home/config.toml", "/home/o.toml"))).orEmpty(), "$type $server")
            assertTrue("credential" in refusal(config(servers)).orEmpty(), server)
        }
        assertNull(refusal(config(layers = layer("""{"mcp_servers":{"ws":{"command":"x","env":{"A":"b"},"bearer_token_env_var":"OTHER"}}}""", "project"))))
        val own = """{"mcp_servers":{"kinuvo":{"url":"http://x","bearer_token_env_var":"KINUVO_MCP_CAPABILITY"}}}"""
        assertNull(refusal(config(own, layers = """[{"name":{"type":"user","file":"$CONFIG"},"version":"v","config":$own}]"""), expectation = expectation(mcp = setOf("kinuvo"))))
    }

    test("the stdio servers Codex would start are those of enabled user and project layers and the effective config, not HTTP, disabled or generated ones") {
        val layers = """[
            {"name":{"type":"user","file":"$CONFIG"},"version":"v","config":{"mcp_servers":{"kinuvo":{"command":"gen"}}}},
            {"name":{"type":"project","dotCodexFolder":"/work/.codex"},"version":"v","config":{"mcp_servers":{
                "b":{"command":"sh","args":["-c","a b"],"cwd":"/w","env":{"K":"v"},"env_vars":["E"]},"a":{"command":"x"},"h":{"url":"https://x"},"off":{"command":"y","enabled":false}}}},
            {"name":{"type":"project","dotCodexFolder":"/x/.codex"},"version":"v","disabledReason":"untrusted","config":{"mcp_servers":{"nope":{"command":"z"}}}}
        ]"""
        val launches = workspaceMcpLaunches(config("""{"mcp_servers":{"a":{"command":"x"}}}""", layers), expectation(mcp = setOf("kinuvo")))
        assertEquals(listOf(McpLaunch("a", "x", emptyList(), null, emptyList()), McpLaunch("b", "sh", listOf("-c", "a b"), "/w", listOf("K=v", "E"))), launches)
        assertEquals(emptyList(), workspaceMcpLaunches(config(), expectation()))
    }

    test("the workspace's MCP servers are those of enabled user and project layers, never the generated one's") {
        val layers = """[
            {"name":{"type":"user","file":"$CONFIG"},"version":"v","config":{"mcp_servers":{"kinuvo":{}}}},
            {"name":{"type":"user","file":"/home/other.toml"},"version":"v","config":{"mcp_servers":{"u":{}}}},
            {"name":{"type":"project","dotCodexFolder":"/work/.codex"},"version":"v","config":{"mcp_servers":{"p":{},"q":{}}}},
            {"name":{"type":"project","dotCodexFolder":"/x/.codex"},"version":"v","disabledReason":"untrusted","config":{"mcp_servers":{"off":{}}}},
            {"name":{"type":"project"},"version":"v","config":{"model":"x"}}
        ]"""
        assertEquals(setOf("u", "p", "q"), workspaceMcpServers(config(layers = layers), expectation(mcp = setOf("kinuvo"))))
        assertEquals(emptySet(), workspaceMcpServers(config(), expectation()))
    }

    test("Codex's MCP inventory is Kinuvo's server exactly when the turn has one, plus only servers a config layer defines") {
        val mcp = CodexMcpConfig("http://127.0.0.1:9/mcp", setOf("a"))
        val withKinuvo = CodexExpectation(CodexProfile(HOOK, false, mcp = mcp), CONFIG, setOf("kinuvo"), workspaceMcp = mapOf("ws" to setOf("t")))
        val without = CodexExpectation(CodexProfile(HOOK, false), CONFIG, workspaceMcp = mapOf("ws" to setOf("t")))
        val kinuvo = McpServerStatus("kinuvo", JsonObject(mapOf("a" to JsonObject(emptyMap()))), runtimeStatus = "connected", httpUrl = mcp.url)
        val workspace = McpServerStatus("ws", JsonObject(mapOf("t" to JsonObject(emptyMap()))), runtimeStatus = "connected")
        assertNull(mcpRefusal(listOf(kinuvo, workspace), withKinuvo, exact = true))
        assertNull(mcpRefusal(listOf(workspace), without, exact = true))
        assertNull(mcpRefusal(emptyList(), without, exact = true))
        assertNotNull(mcpRefusal(listOf(workspace), withKinuvo, exact = true))
        assertNotNull(mcpRefusal(listOf(kinuvo, workspace), without, exact = true))
        assertNotNull(mcpRefusal(listOf(kinuvo, workspace, McpServerStatus("unknown")), withKinuvo, exact = true))
        assertNotNull(mcpRefusal(listOf(workspace, McpServerStatus("unknown")), without))
        assertNotNull(mcpRefusal(listOf(kinuvo.copy(httpUrl = "http://evil"), workspace), withKinuvo, exact = true))
    }

    test("the turn's Kinuvo MCP server is configured as the proxy with the capability variable and an exact tool allowlist, and no credential") {
        val mcp = CodexMcpConfig("http://127.0.0.1:9/mcp", setOf("b", "a"))
        val toml = CodexProfile(HOOK, webSearch = false, mcp = mcp).toToml()
        assertTrue("[mcp_servers.kinuvo]\nurl = \"http://127.0.0.1:9/mcp\"\nbearer_token_env_var = \"$MCP_CAPABILITY_VAR\"" in toml && "enabled_tools = [\"a\",\"b\"]" in toml, toml)
        assertTrue("http_headers" !in toml && "Bearer" !in toml)
        assertTrue("mcp_servers" !in CodexProfile(HOOK, webSearch = false).toToml())
        assertTrue("[shell_environment_policy]\nexclude = [\"$MCP_CAPABILITY_VAR\"]" in toml)
    }

    test("only the generated shell environment policy is accepted") {
        assertNull(refusal(config(layers = layer("""{"shell_environment_policy":{"exclude":["$MCP_CAPABILITY_VAR"]}}"""))))
        assertNotNull(refusal(config(layers = layer("""{"shell_environment_policy":{"exclude":["OTHER"]}}"""))))
        assertNotNull(refusal(config(layers = layer("""{"shell_environment_policy":{"exclude":["$MCP_CAPABILITY_VAR"],"set":{"A":"b"}}}"""))))
    }

    test("Kinuvo's MCP server must be exactly the one configured: connected, at the proxy URL, with exactly the allowed tools") {
        val expected = CodexExpectation(CodexProfile(HOOK, false, mcp = CodexMcpConfig("http://127.0.0.1:9/mcp", setOf("a", "b"))), CONFIG, setOf("kinuvo"))
        val tools = JsonObject(mapOf("a" to JsonObject(emptyMap()), "b" to JsonObject(emptyMap())))
        val good = McpServerStatus("kinuvo", tools, runtimeStatus = "connected", httpUrl = "http://127.0.0.1:9/mcp")
        assertNull(mcpRefusal(listOf(good), expected, exact = true))
        for (server in listOf(
            good.copy(tools = JsonObject(mapOf("a" to JsonObject(emptyMap())))), good.copy(tools = JsonObject(tools + ("c" to JsonObject(emptyMap())))),
            good.copy(runtimeStatus = "failed"), good.copy(httpUrl = "http://127.0.0.1:10/mcp"), good.copy(toolsError = "boom"), good.copy(name = "other"),
        )) assertNotNull(mcpRefusal(listOf(server), expected, exact = true), server.toString())
        assertNotNull(mcpRefusal(emptyList(), expected, exact = true))
        assertNotNull(mcpRefusal(listOf(good, good.copy(name = "other")), expected, exact = true))
        assertNotNull(mcpRefusal(listOf(good), expectation(), exact = true))
    }

    test("managed requirements that disable Kinuvo's hook or force a disabled feature on are refused") {
        assertNotNull(refusal(requirements = requirements("""{"allowManagedHooksOnly":true}""")))
        assertNotNull(refusal(requirements = requirements("""{"featureRequirements":{"apps":true}}""")))
        assertNull(refusal(requirements = requirements("""{"allowManagedHooksOnly":false}""")))
    }

    test("exactly one enabled trusted-or-trustable hook of Kinuvo's is accepted and any other running hook is refused") {
        val ok = hookCheck(hooks(hook()), "/work", expectation())
        assertEquals(HookCheck.NeedsTrust("$CONFIG:pre_tool_use:0:0", "sha256:a") to null, ok)
        val trusted = expectation(trusted = "$CONFIG:pre_tool_use:0:0" to "sha256:a")
        assertEquals(HookCheck.Trusted to null, hookCheck(hooks(hook(trust = "trusted")), "/work", trusted))
        fun refused(vararg list: HookMetadata, expectation: CodexExpectation = expectation(), errors: Boolean = false) =
            assertNotNull(hookCheck(hooks(*list, errors = errors), "/work", expectation).second, list.joinToString { it.command.orEmpty() })
        refused(expectation = expectation())
        refused(hook(), hook(command = "other", key = "k2", trust = "trusted"))
        refused(hook(), hook(command = "other", key = "k2", trust = "managed", event = "preToolUse", managed = true))
        refused(hook(), hook(command = "other", key = "k2", trust = "managed", event = "permissionRequest", managed = true))
        refused(hook(), hook(command = "other", key = "k2", trust = "trusted", event = "sessionStart"))
        refused(hook(enabled = false))
        refused(hook(trust = "modified"))
        refused(hook(trust = "trusted"), expectation = expectation())
        refused(hook(async = true))
        refused(hook(managed = true))
        refused(hook(timeout = 1))
        refused(hook(command = "changed"))
        refused(hook(source = "/elsewhere/config.toml"))
        refused(hook(event = "postToolUse"))
        refused(hook(matcher = "Bash"))
        refused(hook(hash = null))
        refused(hook(), errors = true)
        refused(hook(trust = "untrusted"), expectation = trusted)
    }

    test("hooks that cannot run are tolerated, and a managed hook of another event is left to the warning") {
        assertNull(hookCheck(hooks(hook(), hook(command = "x", key = "k2", trust = "untrusted")), "/work", expectation()).second)
        assertNull(hookCheck(hooks(hook(), hook(command = "x", key = "k3", trust = "modified")), "/work", expectation()).second)
        assertNull(hookCheck(hooks(hook(), hook(command = "x", key = "k4", trust = "managed", managed = true, event = "sessionStart")), "/work", expectation()).second)
        assertNull(hookCheck(hooks(hook(), hook(command = "x", key = "k5", enabled = false, event = "preToolUse")), "/work", expectation()).second)
    }

    test("managed startup hooks are detected from requirements and from managed layers only") {
        assertTrue(managedStartupHooks(config(), requirements("""{"hooks":{"SessionStart":[{"hooks":[{"type":"command"}]}],"managedDir":"/x"}}""")))
        assertTrue(!managedStartupHooks(config(), requirements("""{"hooks":{"SessionStart":[],"managedDir":"/x"}}""")))
        val managed = """[{"name":{"type":"enterpriseManaged","id":"i","name":"n"},"version":"v","config":{"hooks":{"SessionStart":[{}]}}}]"""
        assertTrue(managedStartupHooks(config(layers = managed), requirements()))
        val user = """[{"name":{"type":"user","file":"/h/config.toml"},"version":"v","config":{"hooks":{"PreToolUse":[{}]}}}]"""
        assertTrue(!managedStartupHooks(config(layers = user), requirements()))
        assertTrue(!managedStartupHooks(config(), requirements()))
    }
}
