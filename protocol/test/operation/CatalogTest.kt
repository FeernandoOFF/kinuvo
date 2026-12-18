package kinuvo.protocol.operation

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.WireErrorReason
import kinuvo.protocol.board.TaskError
import kinuvo.protocol.board.TaskOperations
import kinuvo.protocol.routine.RoutineError
import kinuvo.protocol.routine.RoutineOperations
import kinuvo.protocol.execution.ExecutionError
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.knowledge.KnowledgeError
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.knowledge.KnowledgeChange
import kinuvo.protocol.knowledge.NoteRef
import kinuvo.protocol.browser.BrowserError
import kinuvo.protocol.browser.BrowserOperations
import kinuvo.protocol.computer.ComputerError
import kinuvo.protocol.computer.ComputerOperations
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.secret.SecretError
import kinuvo.protocol.secret.SecretOperations
import kinuvo.protocol.secret.SecretRefusal
import kinuvo.protocol.mcp.McpError
import kinuvo.protocol.mcp.McpOperations
import kinuvo.protocol.skill.SkillError
import kinuvo.protocol.skill.SkillOperations
import kinuvo.protocol.provider.ProviderError
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.protocol.screen.ScreenError
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.service.ServiceError
import kinuvo.protocol.service.ServiceOperations
import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginError
import kinuvo.protocol.plugin.PluginInstallation
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.PluginOperations
import kinuvo.protocol.agent.AgentError
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.agent.ConfigScope
import kinuvo.protocol.artifact.ArtifactError
import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionError
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.team.TeamError
import kinuvo.protocol.team.TeamId
import kinuvo.protocol.team.TeamOperations
import kinuvo.protocol.session.AttachmentError
import kinuvo.protocol.session.AttachmentOperations
import kinuvo.protocol.surface.SurfaceError
import kinuvo.protocol.surface.SurfaceOperations
import kinuvo.protocol.voice.VoiceError
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.protocol.workflow.WorkflowError
import kinuvo.protocol.workflow.WorkflowOperations
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

val CatalogTest by testSuite {
    test("operation names are unique") {
        val names = Catalog.operations.map { it.name }
        assertEquals(emptyList(), names.groupBy { it }.filterValues { it.size > 1 }.keys.toList())
    }

    test("every operation but presence declares a capability, and all an error type") {
        Catalog.operations.forEach {
            assertTrue(it.capabilities.isNotEmpty() || it == DeviceOperations.Presence, "${it.name} declares no capability")
            assertTrue(it.errors.name.isNotBlank() && it.errors.descriptor.codes.isNotEmpty(), "${it.name} declares no error codes")
            assertTrue(it.since > 0, "${it.name} since ${it.since}")
        }
    }

    test("every event is declared once, by one family") {
        val names = Catalog.events.map { it.name }
        assertEquals(emptyList(), names.groupBy { it }.filterValues { it.size > 1 }.keys.toList())
        assertEquals(
            setOf(
                "agents.changed", "session.update", "session.changed", "usage", "providers.changed", "routines.changed", "routine.ran", "knowledge.changed",
                "artifact.changed", "artifact.state", "task.changed", "devices.changed", "computer.frame", "computers.changed", "workflows.changed", "workflows.runChanged",
                "teams.changed", "screens.changed", "screens.frame", "screens.status", "browser.changed", "capabilities.changed", "execution.catalog.changed", "voice.call.update",
            ),
            names.toSet(),
        )
        assertEquals(names.size, Catalog.families.sumOf { it.events.size })
    }

    test("events reach Devices, and only the management events reach management access alone") {
        val management = Catalog.events.filter { Capability.Management in it.capabilities }.map { it.name }.toSet()
        assertEquals(
            setOf("execution.catalog.changed", "screens.changed", "screens.frame", "screens.status", "browser.changed", "computers.changed", "computer.frame"),
            management,
        )
        Catalog.events.filter { it.name !in management }.forEach { assertEquals(setOf(Capability.Device), it.capabilities, it.name) }
        Catalog.events.forEach { assertTrue(Capability.Link !in it.capabilities, "${it.name} is never sent over an execution link") }
    }

    test("commands declare retry semantics and queries don't") {
        Catalog.descriptors.forEach {
            when (it.kind) {
                OperationKind.Command -> assertTrue(it.retry != null, "${it.name} has no retry semantics")
                else -> assertEquals(null, it.retry, it.name)
            }
        }
    }

    test("families list their operations in declaration order") {
        assertEquals(
            listOf("knowledge.search", "knowledge.get", "knowledge.changes", "knowledge.undo", "knowledge.settings", "knowledge.saveSettings", "knowledge.test"),
            KnowledgeOperations.operations.map { it.name },
        )
        assertTrue(KnowledgeOperations.operations.all { it in Catalog.operations })
    }

    test("workflows are Management operations that declare their errors and retry semantics") {
        assertEquals(
            listOf("workflows.list", "workflows.get", "workflows.create", "workflows.update", "workflows.delete", "workflows.run", "workflows.retry", "workflows.cancel", "workflows.runs"),
            WorkflowOperations.operations.map { it.name },
        )
        assertTrue(WorkflowOperations.operations.all { it in Catalog.operations })
        val descriptors = WorkflowOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(setOf(Capability.Management), it.capabilities, it.name)
            assertEquals(ErrorTypeDescriptor("workflows", setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(
            mapOf("workflows.create" to Retry.Never, "workflows.update" to Retry.Never, "workflows.delete" to Retry.Never, "workflows.run" to Retry.Never,
                "workflows.retry" to Retry.Never, "workflows.cancel" to Retry.Idempotent),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        assertEquals(setOf("workflows.list", "workflows.get", "workflows.runs"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams),
            listOf(WorkflowError.NotFound("x"), WorkflowError.Conflict("x"), WorkflowError.Invalid("x")).map { it.code }.toSet())
        assertTrue(listOf(WorkflowError.NotFound("x"), WorkflowError.Conflict("x"), WorkflowError.Invalid("x")).all { it.code in WorkflowError.descriptor.codes })
    }

    test("secrets are Management operations; connecting and disconnecting are never resent") {
        assertEquals(listOf("secrets.status", "secrets.connect", "secrets.disconnect", "secrets.browse", "secrets.refresh"), SecretOperations.operations.map { it.name })
        assertTrue(SecretOperations.operations.all { it in Catalog.operations })
        val descriptors = SecretOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(setOf(Capability.Management), it.capabilities, it.name)
            assertEquals(ErrorTypeDescriptor("secrets", setOf(WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(setOf("secrets.status", "secrets.browse"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            mapOf("secrets.connect" to Retry.Never, "secrets.disconnect" to Retry.Never, "secrets.refresh" to Retry.Idempotent),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        val errors = listOf(SecretError.UnknownProvider("x"), SecretError.Unavailable(SecretRefusal.CliMissing), SecretError.TokenRejected)
        assertEquals(setOf(WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.InvalidParams), errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in SecretError.descriptor.codes })
        assertEquals(setOf("secrets.connect"), descriptors.filterValues { it.sensitive }.keys)
        assertTrue(SecretRefusal.entries.none { it.text.isBlank() })
    }

    test("agents are read by Devices and managed by Management; creating, deleting and testing are never resent") {
        assertEquals(
            listOf("agents.list", "agent.get", "agent.create", "agent.update", "agent.delete", "exec.test", "rules.server", "rules.saveServer"),
            AgentOperations.operations.map { it.name },
        )
        assertTrue(AgentOperations.operations.all { it in Catalog.operations })
        val descriptors = AgentOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(ErrorTypeDescriptor("agents", setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(setOf("agents.list", "agent.get"), descriptors.filterValues { it.capabilities == setOf(Capability.Device) }.keys)
        assertEquals(descriptors.keys - setOf("agents.list", "agent.get"), descriptors.filterValues { it.capabilities == setOf(Capability.Management) }.keys)
        assertEquals(setOf("agents.list", "agent.get", "rules.server"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            mapOf("agent.create" to Retry.Never, "agent.update" to Retry.Idempotent, "agent.delete" to Retry.Never, "exec.test" to Retry.Never, "rules.saveServer" to Retry.Idempotent),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        val errors = listOf(AgentError.NotFound(AgentId("x")), AgentError.ShellInUse, AgentError.OnlyAgent, AgentError.Running(AgentId("x")), AgentError.ReservedId, AgentError.Conflict("x"), AgentError.Invalid("x"))
        assertEquals(setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams), errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in AgentError.descriptor.codes })
        assertEquals("No agent 'x'", AgentError.NotFound(AgentId("x")).message)
        assertTrue(descriptors.values.none { it.sensitive })
    }

    test("sessions are read and driven by Devices, configured by Management; creating and sending are never resent") {
        assertEquals(
            listOf("sessions.list", "session.get", "session.create", "session.update", "session.configure", "session.capabilities", "session.historyRange", "session.history", "session.subscribe", "session.unsubscribe", "session.respond", "session.respondBatch", "session.setHarnessOption", "reflection.review", "sessions.view"),
            SessionOperations.operations.map { it.name },
        )
        assertEquals(listOf("chat.send", "chat.cancelQueued", "chat.stop"), ChatOperations.operations.map { it.name })
        val operations = SessionOperations.operations + ChatOperations.operations
        assertTrue(operations.all { it in Catalog.operations })
        val descriptors = operations.associate { it.name to it.descriptor }
        val codes = setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams, WireErrorCode.Forbidden, WireErrorCode.Unavailable)
        descriptors.values.forEach { assertEquals(ErrorTypeDescriptor("sessions", codes), it.errors, it.name) }
        val management = setOf("session.configure", "session.setHarnessOption", "reflection.review")
        assertEquals(management, descriptors.filterValues { it.capabilities == setOf(Capability.Management) }.keys)
        assertEquals(descriptors.keys - management, descriptors.filterValues { it.capabilities == setOf(Capability.Device) }.keys)
        val queries = setOf("sessions.list", "session.get", "session.capabilities", "session.historyRange", "session.history")
        assertEquals(queries, descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(setOf("sessions.view"), descriptors.filterValues { it.kind == OperationKind.View }.keys)
        assertEquals(setOf(Retry.Never), descriptors.filterKeys { it in setOf("session.create", "chat.send", "session.respondBatch") }.values.map { it.retry }.toSet())
        assertEquals(descriptors.keys - queries - setOf("session.create", "chat.send", "session.respondBatch", "sessions.view"), descriptors.filterValues { it.retry == Retry.Idempotent }.keys)
        assertTrue(descriptors.values.none { it.sensitive })
        val errors = listOf(
            SessionError.NotFound(SessionId("s")), SessionError.NotOfAgent(SessionId("s"), AgentId("a")), SessionError.Unknown, SessionError.CannotResume, SessionError.NoAgent(AgentId("a")),
            SessionError.ManagementRequired, SessionError.Invalid("x"), SessionError.Conflict("x"), SessionError.NotReady("x"),
        )
        assertEquals(codes, errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in SessionError.descriptor.codes })
        assertEquals("No session 's' for agent 'a'", errors[1].message)
        assertEquals("No agent 'a'", errors[4].message)
    }

    test("screens are Management operations and none of their commands is resent") {
        assertEquals(
            listOf("screens.open", "screens.list", "screens.watch", "screens.unwatch", "screens.ack", "screens.control", "screens.input", "screens.command"),
            ScreenOperations.operations.map { it.name },
        )
        assertTrue(ScreenOperations.operations.all { it in Catalog.operations })
        val descriptors = ScreenOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(setOf(Capability.Management), it.capabilities, it.name)
            assertEquals(ErrorTypeDescriptor("screens", setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(setOf("screens.list"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            (descriptors.keys - "screens.list").associateWith { Retry.Never },
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        val errors = listOf(ScreenError.NoComputer("x"), ScreenError.NoAgent(AgentId("x")), ScreenError.NoSubscription, ScreenError.Conflict("x"), ScreenError.BrowserUnavailable, ScreenError.BrowserDisabled, ScreenError.BrowserManaged, ScreenError.NoTab("x"), ScreenError.Invalid("x"))
        assertEquals(setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.Unavailable, WireErrorCode.InvalidParams), errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in ScreenError.descriptor.codes })
    }

    test("computers and the browser are Management operations; acting is a Device call and input and commands are never resent") {
        assertEquals(listOf("computer.act", "computers.list", "computer.watch", "computer.input", "computer.takeover"), ComputerOperations.operations.map { it.name })
        assertEquals(listOf("browser.presentation", "browser.savePresentation", "browser.tabs", "browser.command"), BrowserOperations.operations.map { it.name })
        assertTrue((ComputerOperations.operations + BrowserOperations.operations).all { it in Catalog.operations })
        val computers = ComputerOperations.operations.associate { it.name to it.descriptor }
        val browser = BrowserOperations.operations.associate { it.name to it.descriptor }
        assertEquals(OperationKind.DeviceCall, computers.getValue("computer.act").kind)
        assertEquals(setOf(Capability.Device), computers.getValue("computer.act").capabilities)
        (computers - "computer.act").values.plus(browser.values).forEach { assertEquals(setOf(Capability.Management), it.capabilities, it.name) }
        computers.values.forEach { assertEquals(ErrorTypeDescriptor("computers", setOf(WireErrorCode.Unavailable)), it.errors, it.name) }
        browser.values.forEach { assertEquals(ErrorTypeDescriptor("browser", setOf(WireErrorCode.NotFound, WireErrorCode.Unavailable)), it.errors, it.name) }
        assertEquals(setOf("computers.list", "browser.presentation", "browser.tabs"), (computers + browser).filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            mapOf("computer.watch" to Retry.Idempotent, "computer.input" to Retry.Never, "computer.takeover" to Retry.Never, "browser.savePresentation" to Retry.Idempotent, "browser.command" to Retry.Never),
            (computers + browser).filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        assertEquals(setOf("computer.input", "browser.command"), (computers + browser).filterValues { it.sensitive }.keys)
        val errors = listOf(BrowserError.NoAgent(AgentId("x")), BrowserError.Unavailable, BrowserError.Managed, BrowserError.Disabled, BrowserError.UseScreens, BrowserError.SettingsFailed("x"))
        assertEquals(BrowserError.descriptor.codes, errors.map { it.code }.toSet())
        assertEquals(ComputerError.descriptor.codes, listOf(ComputerError.UseWatch, ComputerError.UseInput, ComputerError.UseControl).map { it.code }.toSet())
    }

    test("skills read for Devices and write for management, and a delete is never resent") {
        assertEquals(listOf("skills.list", "skill.get", "skill.save", "skill.delete"), SkillOperations.operations.map { it.name })
        assertTrue(SkillOperations.operations.all { it in Catalog.operations })
        val descriptors = SkillOperations.operations.associateBy { it.name }.mapValues { it.value.descriptor }
        descriptors.values.forEach { assertEquals(ErrorTypeDescriptor("skills", setOf(WireErrorCode.NotFound, WireErrorCode.InvalidParams)), it.errors, it.name) }
        assertEquals(setOf(Capability.Device), descriptors.getValue("skills.list").capabilities)
        assertEquals(setOf(Capability.Device), descriptors.getValue("skill.get").capabilities)
        assertEquals(setOf(Capability.Management), descriptors.getValue("skill.save").capabilities)
        assertEquals(setOf(Capability.Management), descriptors.getValue("skill.delete").capabilities)
        assertEquals(setOf(OperationKind.Query), setOf(descriptors.getValue("skills.list").kind, descriptors.getValue("skill.get").kind))
        assertEquals(Retry.Idempotent, descriptors.getValue("skill.save").retry)
        assertEquals(Retry.Never, descriptors.getValue("skill.delete").retry)
        val errors = listOf(SkillError.NoAgent(AgentId("x")), SkillError.NoSkill("x"), SkillError.NotInScope("x", "shared"), SkillError.Invalid("x"))
        assertEquals(setOf(WireErrorCode.NotFound, WireErrorCode.InvalidParams), errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in SkillError.descriptor.codes })
    }

    test("MCP management is for management, apps for Devices, and credentials and sign-ins are marked") {
        assertEquals(
            listOf("mcp.list", "mcp.save", "mcp.remove", "mcp.test", "mcp.login", "mcp.loginComplete", "mcp.logout", "apps.resource", "apps.callTool"),
            McpOperations.operations.map { it.name },
        )
        assertTrue(McpOperations.operations.all { it in Catalog.operations })
        val descriptors = McpOperations.operations.associateBy { it.name }.mapValues { it.value.descriptor }
        descriptors.values.forEach {
            assertEquals(ErrorTypeDescriptor("mcp", setOf(WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.Conflict, WireErrorCode.InvalidParams)), it.errors, it.name)
            assertEquals(if (it.name.startsWith("apps.")) setOf(Capability.Device) else setOf(Capability.Management), it.capabilities, it.name)
        }
        assertEquals(setOf("mcp.list", "apps.resource"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            mapOf("mcp.save" to Retry.Idempotent, "mcp.remove" to Retry.Never, "mcp.test" to Retry.Idempotent, "mcp.login" to Retry.Never, "mcp.loginComplete" to Retry.Never, "mcp.logout" to Retry.Idempotent, "apps.callTool" to Retry.Never),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        assertEquals(setOf("mcp.save", "mcp.loginComplete"), descriptors.filterValues { it.sensitive }.keys)
        val errors = listOf(McpError.NoAgent(AgentId("x")), McpError.NoServer("x"), McpError.NoApp, McpError.NotInstalled, McpError.AppsUnavailable, McpError.SignInFailed("x"), McpError.Conflict("x"), McpError.Invalid("x"))
        assertEquals(setOf(WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.Conflict, WireErrorCode.InvalidParams), errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in McpError.descriptor.codes })
        assertEquals("No MCP server 'x' in shared config", McpError.NoServer("x", ConfigScope.Shared).message)
    }

    test("providers declare their errors, Device reads apart from management, and retry only what a resend leaves unchanged") {
        assertEquals(
            listOf("models.list", "providers.list", "providers.discoverEndpoint", "providers.saveEndpoint", "providers.signIn", "providers.signInCancel", "providers.signInComplete", "providers.login",
                "providers.apiKey", "providers.logout", "providers.download", "providers.cancelDownload", "providers.removeModel", "models.image", "models.saveImage"),
            ProviderOperations.operations.map { it.name },
        )
        assertTrue(ProviderOperations.operations.all { it in Catalog.operations })
        val descriptors = ProviderOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(ErrorTypeDescriptor("providers", setOf(WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.InvalidParams, WireErrorCode.Conflict)), it.errors, it.name)
        }
        assertEquals(setOf("models.list"), descriptors.filterValues { Capability.Management !in it.capabilities }.keys)
        assertEquals(setOf(Capability.Device), descriptors.getValue("models.list").capabilities)
        assertEquals(setOf("models.list", "providers.list", "providers.discoverEndpoint", "models.image"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            mapOf("providers.saveEndpoint" to Retry.Never, "providers.signIn" to Retry.Never, "providers.signInComplete" to Retry.Never, "providers.login" to Retry.Never, "providers.download" to Retry.Never,
                "providers.signInCancel" to Retry.Idempotent, "providers.apiKey" to Retry.Idempotent, "providers.logout" to Retry.Never, "providers.cancelDownload" to Retry.Idempotent,
                "providers.removeModel" to Retry.Idempotent, "models.saveImage" to Retry.Idempotent),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        assertEquals(setOf("providers.discoverEndpoint", "providers.saveEndpoint", "providers.signInComplete", "providers.apiKey"), descriptors.filterValues { it.sensitive }.keys)
        val errors = listOf(ProviderError.NoProvider("x"), ProviderError.NoCustomEndpoints, ProviderError.Invalid("x"), ProviderError.Conflict("x"), ProviderError.Failed("x"))
        assertEquals(setOf(WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.InvalidParams, WireErrorCode.Conflict), errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in ProviderError.descriptor.codes })
    }

    test("voice splits Device speech and calls from Management models, and declares its retry semantics") {
        assertEquals(
            listOf(
                "voice.models", "voice.download", "voice.cancelDownload", "voice.remove", "voice.select", "voice.language", "voice.setup", "voice.transcribe", "voice.synthesize", "voice.cancel",
                "voice.live.settings", "voice.live.save", "voice.call.start", "voice.call.peer", "voice.call.pause", "voice.call.resume", "voice.call.end",
            ),
            VoiceOperations.operations.map { it.name },
        )
        assertEquals(listOf("voice.call.update"), VoiceOperations.events.map { it.name })
        assertEquals(setOf(Capability.Device), VoiceOperations.events.single().capabilities)
        assertTrue(VoiceOperations.operations.all { it in Catalog.operations })
        val descriptors = VoiceOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(ErrorTypeDescriptor("voice", setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(
            setOf("voice.models", "voice.download", "voice.cancelDownload", "voice.remove", "voice.select", "voice.language", "voice.live.save"),
            descriptors.filterValues { it.capabilities == setOf(Capability.Management) }.keys,
        )
        assertEquals(
            descriptors.keys - descriptors.filterValues { it.capabilities == setOf(Capability.Management) }.keys,
            descriptors.filterValues { it.capabilities == setOf(Capability.Device) }.keys,
        )
        assertEquals(setOf("voice.models", "voice.setup", "voice.live.settings"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            (descriptors.keys - setOf("voice.models", "voice.setup", "voice.live.settings")).associateWith { Retry.Idempotent } + mapOf("voice.download" to Retry.Never, "voice.call.start" to Retry.Never),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        val errors = listOf(
            VoiceError.NoDownloads, VoiceError.NoTranscription, VoiceError.NoSynthesis, VoiceError.NoLiveVoice, VoiceError.RequestActive, VoiceError.CallActive,
            VoiceError.NoAgent(AgentId("x")), VoiceError.NoModel("m"), VoiceError.CallFailed("x"), VoiceError.Conflict("x"), VoiceError.Invalid("x"),
        )
        assertEquals(VoiceError.descriptor.codes, errors.map { it.code }.toSet())
        assertEquals("No voice model 'm'", errors[7].message)
    }

    test("execution declares its errors, gates Link and Device apart from management, and retries only what a resend leaves unchanged") {
        assertEquals(
            listOf("execution.catalog", "execution.connection.check", "execution.connection.save", "execution.connection.delete", "execution.agent.save", "execution.agent.delete", "execution.snapshot", "execution.resume",
                "execution.close", "execution.exposure.list", "execution.exposure.grant", "execution.exposure.invite", "execution.exposure.revoke", "execution.remote.discover", "execution.remote.save", "execution.remote.join", "execution.remote.call", "execution.remote.policy", "execution.remote.agents", "execution.remote.session.create", "execution.remote.send",
                "execution.remote.cancel", "execution.remote.answer", "execution.remote.session.view", "execution.remote.receipt", "execution.remote.session.historyRange"),
            ExecutionOperations.operations.map { it.name },
        )
        assertTrue(ExecutionOperations.operations.all { it in Catalog.operations })
        val descriptors = ExecutionOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(ErrorTypeDescriptor("execution", setOf(WireErrorCode.Unavailable, WireErrorCode.Conflict, WireErrorCode.Forbidden, WireErrorCode.InvalidParams, WireErrorCode.NotFound)), it.errors, it.name)
        }
        assertEquals(setOf("execution.snapshot", "execution.resume", "execution.close"), descriptors.filterValues { it.capabilities == setOf(Capability.Device) }.keys)
        val linked = setOf("execution.remote.call", "execution.remote.policy", "execution.remote.agents", "execution.remote.session.create", "execution.remote.send", "execution.remote.cancel", "execution.remote.answer", "execution.remote.session.view", "execution.remote.receipt", "execution.remote.session.historyRange")
        assertEquals(linked, descriptors.filterValues { it.capabilities == setOf(Capability.Link) }.keys)
        assertTrue(descriptors.filterKeys { it !in (linked + setOf("execution.snapshot", "execution.resume", "execution.close")) }.all { it.value.capabilities == setOf(Capability.Management) })
        assertEquals(setOf("execution.catalog", "execution.connection.check", "execution.snapshot", "execution.exposure.list", "execution.remote.discover", "execution.remote.policy", "execution.remote.agents", "execution.remote.receipt", "execution.remote.session.historyRange"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            mapOf("execution.resume" to Retry.Never, "execution.exposure.grant" to Retry.Never, "execution.exposure.invite" to Retry.Never, "execution.remote.join" to Retry.Never, "execution.remote.call" to Retry.Never, "execution.remote.session.create" to Retry.Never, "execution.remote.send" to Retry.Never,
                "execution.remote.cancel" to Retry.Idempotent, "execution.remote.answer" to Retry.Idempotent,
                "execution.connection.save" to Retry.Idempotent, "execution.connection.delete" to Retry.Idempotent, "execution.agent.save" to Retry.Idempotent, "execution.agent.delete" to Retry.Idempotent,
                "execution.close" to Retry.Idempotent, "execution.exposure.revoke" to Retry.Idempotent, "execution.remote.save" to Retry.Idempotent),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        assertEquals(setOf("execution.connection.check", "execution.connection.save", "execution.remote.save", "execution.remote.join"), descriptors.filterValues { it.sensitive }.keys)
        val errors = listOf(ExecutionError.NoRemoteServers, ExecutionError.ConnectionInUse, ExecutionError.AccessRevoked, ExecutionError.Invalid("x"), ExecutionError.NotFound("x"), ExecutionError.Conflict("x"), ExecutionError.Failed("x"))
        assertEquals(setOf(WireErrorCode.Unavailable, WireErrorCode.Conflict, WireErrorCode.Forbidden, WireErrorCode.InvalidParams, WireErrorCode.NotFound), errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in ExecutionError.descriptor.codes })
    }

    test("attachments and surfaces are Device operations, and only an upload is never resent") {
        assertEquals(listOf("attachments.upload", "attachments.get"), AttachmentOperations.operations.map { it.name })
        assertEquals(listOf("surfaces.image", "surfaces.catalogs"), SurfaceOperations.operations.map { it.name })
        val operations = AttachmentOperations.operations + SurfaceOperations.operations
        assertTrue(operations.all { it in Catalog.operations })
        assertTrue(operations.all { it.capabilities == setOf(Capability.Device) })
        assertEquals(ErrorTypeDescriptor("attachments", setOf(WireErrorCode.InvalidParams, WireErrorCode.NotFound)), AttachmentOperations.Upload.descriptor.errors)
        assertEquals(ErrorTypeDescriptor("surfaces", setOf(WireErrorCode.InvalidParams, WireErrorCode.Unavailable)), SurfaceOperations.Image.descriptor.errors)
        assertEquals(setOf("attachments.get", "surfaces.image"), operations.filter { it.kind == OperationKind.Query }.map { it.name }.toSet())
        assertEquals(Retry.Never, AttachmentOperations.Upload.descriptor.retry)
        assertEquals(Retry.Idempotent, SurfaceOperations.Catalogs.descriptor.retry)
        assertEquals(AttachmentError.descriptor.codes, listOf(AttachmentError.Invalid("x"), AttachmentError.NotFound).map { it.code }.toSet())
        assertEquals(SurfaceError.descriptor.codes, listOf(SurfaceError.Invalid("x"), SurfaceError.Failed("x")).map { it.code }.toSet())
    }

    test("devices split Management pairing from Device calls, open presence to any caller, and never resend a rotation") {
        assertEquals(
            listOf("device.tools", "device.push", "device.rotateToken", "pairing.code", "devices.list", "devices.revoke", "client.presence", "device.read"),
            DeviceOperations.operations.map { it.name },
        )
        assertTrue(DeviceOperations.operations.all { it in Catalog.operations })
        val descriptors = DeviceOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(ErrorTypeDescriptor("devices", setOf(WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.Forbidden, WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(setOf("pairing.code"), descriptors.filterValues { it.capabilities == setOf(Capability.Management) }.keys)
        assertEquals(setOf("client.presence"), descriptors.filterValues { it.capabilities.isEmpty() }.keys)
        assertEquals(setOf("device.tools", "device.push", "device.rotateToken", "devices.list", "devices.revoke", "device.read"), descriptors.filterValues { it.capabilities == setOf(Capability.Device) }.keys)
        assertEquals(setOf("devices.list"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(setOf("device.read"), descriptors.filterValues { it.kind == OperationKind.DeviceCall }.keys)
        assertIs<Payloads.DeviceCall>(descriptors.getValue("device.read").payloads)
        assertEquals(
            mapOf("device.tools" to Retry.Idempotent, "device.push" to Retry.Idempotent, "device.rotateToken" to Retry.Never, "pairing.code" to Retry.Never,
                "devices.revoke" to Retry.Idempotent, "client.presence" to Retry.Idempotent),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        assertEquals(setOf("device.push"), descriptors.filterValues { it.sensitive }.keys)
        val errors = listOf(DeviceError.NotFound("x"), DeviceError.BrowserCredentials, DeviceError.CannotPair, DeviceError.ManagementRequired, DeviceError.Invalid("x"))
        assertEquals(DeviceError.descriptor.codes, errors.map { it.code }.toSet())
        assertEquals("No paired Device 'x'", errors[0].message)
        assertEquals(WireErrorReason.Management, (DeviceError.ManagementRequired.data as JsonObject)["reason"]?.jsonPrimitive?.content)
    }

    test("services are Management operations, and testing one is never resent") {
        assertEquals(listOf("service.settings", "service.save", "service.test"), ServiceOperations.operations.map { it.name })
        assertTrue(ServiceOperations.operations.all { it in Catalog.operations })
        val descriptors = ServiceOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(setOf(Capability.Management), it.capabilities, it.name)
            assertEquals(ErrorTypeDescriptor("services", setOf(WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(setOf("service.settings"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(mapOf("service.save" to Retry.Idempotent, "service.test" to Retry.Never), descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry })
        assertEquals(setOf("service.save", "service.test"), descriptors.filterValues { it.sensitive }.keys)
        assertEquals(WireErrorCode.InvalidParams, ServiceError.Invalid("x").code)
        assertTrue(ServiceError.Invalid("x").code in ServiceError.descriptor.codes)
    }

    test("plugin installations are Management operations, and installing is never resent") {
        assertEquals(listOf("plugin.installations", "plugin.installation", "plugin.install", "plugin.configure", "plugin.approve", "plugin.uninstall"), PluginOperations.operations.map { it.name })
        assertTrue(PluginOperations.operations.all { it in Catalog.operations })
        val descriptors = PluginOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(setOf(Capability.Management), it.capabilities, it.name)
            assertEquals(ErrorTypeDescriptor("plugins", setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(mapOf("plugin.install" to Retry.Never, "plugin.configure" to Retry.Idempotent, "plugin.approve" to Retry.Idempotent, "plugin.uninstall" to Retry.Idempotent),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry })
        assertEquals(setOf("plugin.install", "plugin.configure"), descriptors.filterValues { it.sensitive }.keys)
        val errors = listOf(PluginError.NoPlugin("x"), PluginError.NotInstalled(PluginInstanceId("x")), PluginError.Installed(PluginInstanceId("x")), PluginError.Invalid("x"))
        assertEquals(PluginError.descriptor.codes, errors.map { it.code }.toSet())
        val pending = PluginInstallation(PluginInstanceId("x"), "x", requested = PluginAccess(setOf("url"), secrets = setOf("token")), approved = PluginAccess(setOf("url")))
        assertEquals(PluginAccess(secrets = setOf("token")), pending.pending)
    }

    test("tasks and routines are declared in order, Device reads apart from management") {
        assertEquals(
            listOf("tasks.lists", "tasks.list", "task.create", "task.update", "tasks.settings", "tasks.saveSettings", "tasks.providerLists", "tasks.authorize"),
            TaskOperations.operations.map { it.name },
        )
        assertEquals(listOf("routines.list", "routine.create", "routine.update", "routine.run", "routine.remove"), RoutineOperations.operations.map { it.name })
        assertTrue((TaskOperations.operations + RoutineOperations.operations).all { it in Catalog.operations })
        val device = TaskOperations.operations.filter { Capability.Management !in it.capabilities }
        assertEquals(listOf("tasks.lists", "tasks.list", "task.create", "task.update"), device.map { it.name })
        assertTrue(device.all { it.capabilities == setOf(Capability.Device) })
        assertTrue(RoutineOperations.operations.all { it.capabilities == setOf(Capability.Management) })
    }

    test("tasks and routines mark every command that a resend would repeat") {
        fun retries(family: OperationFamily<*>) = family.operations.map { it.descriptor }.filter { it.kind == OperationKind.Command }.associate { it.name to it.retry }
        assertEquals(
            mapOf("task.create" to Retry.Never, "task.update" to Retry.Never, "tasks.saveSettings" to Retry.Idempotent, "tasks.authorize" to Retry.Never),
            retries(TaskOperations),
        )
        assertEquals(
            mapOf("routine.create" to Retry.Never, "routine.update" to Retry.Never, "routine.run" to Retry.Never, "routine.remove" to Retry.Idempotent),
            retries(RoutineOperations),
        )
    }

    test("task and routine errors carry the codes their type declares") {
        val tasks = listOf(TaskError.NoTask("t"), TaskError.NoList("l", listOf("a", "b")), TaskError.NoProvider("p", listOf("local")), TaskError.NoAgent("a"), TaskError.AccessDenied("allow it"), TaskError.NoLists, TaskError.Invalid("why"))
        assertEquals(TaskError.descriptor.codes, tasks.map { it.code }.toSet())
        assertEquals("No list 'l'; lists: a, b", tasks[1].message)
        val routines = listOf(RoutineError.NotFound("r"), RoutineError.NoAgent(kinuvo.protocol.agent.AgentId("a")), RoutineError.NoSession("s"), RoutineError.NoScheduler, RoutineError.Invalid("why"))
        assertEquals(RoutineError.descriptor.codes, routines.map { it.code }.toSet())
        assertEquals("No agent 'a'", routines[1].message)
    }

    test("artifacts split Device reads and state from Management edits, and declare their retry semantics") {
        assertEquals(
            listOf("artifacts.list", "artifact.get", "artifact.files", "artifact.file", "artifact.save", "artifact.delete", "artifact.state.watch", "artifact.state.unwatch", "artifact.state.set"),
            ArtifactOperations.operations.map { it.name },
        )
        assertTrue(ArtifactOperations.operations.all { it in Catalog.operations })
        val descriptors = ArtifactOperations.operations.associate { it.name to it.descriptor }
        descriptors.values.forEach {
            assertEquals(ErrorTypeDescriptor("artifacts", setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)), it.errors, it.name)
        }
        assertEquals(setOf("artifact.save", "artifact.delete"), descriptors.filterValues { Capability.Management in it.capabilities }.keys)
        assertEquals(setOf(Capability.Management), descriptors.getValue("artifact.save").capabilities)
        assertEquals(
            (descriptors.keys - setOf("artifact.save", "artifact.delete")),
            descriptors.filterValues { it.capabilities == setOf(Capability.Device) }.keys,
        )
        assertEquals(setOf("artifacts.list", "artifact.get", "artifact.files", "artifact.file"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        assertEquals(
            listOf("artifact.save", "artifact.delete", "artifact.state.watch", "artifact.state.unwatch", "artifact.state.set").associateWith { Retry.Never },
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        val errors = listOf(ArtifactError.NotFound("x"), ArtifactError.FileNotFound("x", "y"), ArtifactError.NotWatching("x"), ArtifactError.Invalid("x"))
        assertEquals(setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams), errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in ArtifactError.descriptor.codes })
    }

    test("teams are Device operations that declare their errors and retry semantics") {
        assertEquals(
            listOf("teams.list", "teams.get", "teams.create", "teams.update", "teams.delete", "teams.send", "teams.stop", "teams.respond"),
            TeamOperations.operations.map { it.name },
        )
        assertTrue(TeamOperations.operations.all { it in Catalog.operations })
        val descriptors = TeamOperations.operations.associate { it.name to it.descriptor }
        val codes = setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams, WireErrorCode.Forbidden)
        descriptors.values.forEach {
            assertEquals(setOf(Capability.Device), it.capabilities, it.name)
            assertEquals(ErrorTypeDescriptor("teams", codes), it.errors, it.name)
        }
        assertEquals(
            mapOf("teams.create" to Retry.Never, "teams.update" to Retry.Never, "teams.delete" to Retry.Idempotent, "teams.send" to Retry.Never,
                "teams.stop" to Retry.Never, "teams.respond" to Retry.Idempotent),
            descriptors.filterValues { it.kind == OperationKind.Command }.mapValues { it.value.retry },
        )
        assertEquals(setOf("teams.list", "teams.get"), descriptors.filterValues { it.kind == OperationKind.Query }.keys)
        val errors = listOf(TeamError.Missing(TeamId("x")), TeamError.Busy, TeamError.AgentMissing(AgentId("x")), TeamError.Invalid("x"), TeamError.ManagementRequired)
        assertEquals(codes, errors.map { it.code }.toSet())
        assertTrue(errors.all { it.code in TeamError.descriptor.codes })
    }

    test("a declared error carries a code of its type") {
        assertEquals(WireErrorCode.NotFound, KnowledgeError.NoteNotFound("x").code)
        assertTrue(KnowledgeError.NoteNotFound("x").code in KnowledgeError.descriptor.codes)
    }

    test("descriptors are data") {
        val serializer = ListSerializer(OperationDescriptor.serializer())
        val json = ProtocolJson.encodeToString(serializer, Catalog.descriptors)
        assertEquals(Catalog.descriptors, ProtocolJson.decodeFromString(serializer, json))
        val undo = KnowledgeOperations.Undo.descriptor
        assertEquals(OperationKind.Command, undo.kind)
        assertEquals(setOf(Capability.Management), undo.capabilities)
        assertEquals(ErrorTypeDescriptor("knowledge", setOf(WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)), undo.errors)
        assertEquals(Retry.Idempotent, undo.retry)
    }

    test("unary payloads describe params and result") {
        val get = assertIs<Payloads.Unary>(KnowledgeOperations.GetNote.descriptor.payloads)
        assertEquals(PayloadDescriptor(TypeShape.Ref(NoteRef.serializer().descriptor.serialName),
            mapOf(NoteRef.serializer().descriptor.serialName to TypeDefinition.Object(listOf(Field("ref", TypeShape.Text))))), get.params)
        val changes = assertIs<Payloads.Unary>(KnowledgeOperations.Changes.descriptor.payloads).result
        val change = KnowledgeChange.serializer().descriptor.serialName
        assertEquals(TypeShape.ListOf(TypeShape.Ref(change)), changes.root)
        val fields = assertIs<TypeDefinition.Object>(changes.definitions[change]).fields.associateBy { it.name }
        assertEquals(Field("at", TypeShape.Integer), fields["at"])
        assertEquals(Field("agentId", TypeShape.Nullable(TypeShape.Text), optional = true), fields["agentId"])
        assertEquals(TypeShape.Json, fields["undo"]?.shape)
        val unit = assertIs<Payloads.Unary>(KnowledgeOperations.Settings.descriptor.payloads).params
        assertEquals(TypeDefinition.Object(), unit.definitions[(unit.root as TypeShape.Ref).name])
    }

    test("every kind carries its own payload slots") {
        val descriptors = Probes.operations.associate { it.name to it.descriptor }
        assertIs<Payloads.View>(descriptors.getValue("probe.watch").payloads).also { assertEquals(TypeShape.ListOf(TypeShape.Text), it.delta.root) }
        assertIs<Payloads.Run>(descriptors.getValue("probe.run").payloads).also { assertEquals(TypeShape.Ref(Shape.serializer().descriptor.serialName), it.event.root) }
        assertIs<Payloads.DeviceCall>(descriptors.getValue("probe.read").payloads).also { assertEquals(TypeShape.Flag, it.reply.root) }
        assertEquals(listOf("probe.changed"), Probes.events.map { it.name })
        assertEquals(TypeShape.Nullable(TypeShape.Integer), Probes.Changed.descriptor.payload.root)
        assertFailsWith<IllegalArgumentException> { descriptors.getValue("probe.read").copy(kind = OperationKind.Query) }
    }

    test("each instantiation of a generic type gets its own definition") {
        val payload = Boxes.serializer().descriptor.toPayload()
        val box = Box.serializer(String.serializer()).descriptor.serialName
        val fields = assertIs<TypeDefinition.Object>(payload.definitions[Boxes.serializer().descriptor.serialName]).fields.associate { it.name to it.shape }
        assertEquals(TypeShape.Ref(box), fields["text"])
        assertEquals(fields["text"], fields["again"])
        val shapes = listOf("text", "number", "texts", "numbers").map { name ->
            val ref = assertIs<TypeShape.Ref>(fields[name])
            assertIs<TypeDefinition.Object>(payload.definitions[ref.name]).fields.single().shape
        }
        assertEquals(listOf(TypeShape.Text, TypeShape.Integer, TypeShape.ListOf(TypeShape.Text), TypeShape.ListOf(TypeShape.Integer)), shapes)
        assertEquals(4, fields.values.toSet().size)
    }

    test("recursive and sealed types stay finite") {
        val payload = Shape.serializer().descriptor.toPayload()
        val shape = Shape.serializer().descriptor.serialName
        val group = Shape.Group.serializer().descriptor.serialName
        val dot = Shape.Dot.serializer().descriptor.serialName
        assertEquals(TypeDefinition.Union(listOf(Variant("dot", TypeShape.Ref(dot)), Variant("group", TypeShape.Ref(group)))), payload.definitions[shape])
        assertEquals(TypeDefinition.Object(listOf(Field("parts", TypeShape.ListOf(TypeShape.Ref(shape))))), payload.definitions[group])
        assertEquals(TypeDefinition.Enumeration(listOf("Red", "Blue")), payload.definitions[Tint.serializer().descriptor.serialName])
        val json = ProtocolJson.encodeToString(PayloadDescriptor.serializer(), payload)
        assertEquals(payload, ProtocolJson.decodeFromString(PayloadDescriptor.serializer(), json))
    }
}

@Serializable private enum class Tint { Red, Blue }

@Serializable private data class Box<T>(val value: T)

@Serializable private data class Boxes(val text: Box<String>, val number: Box<Int>, val again: Box<String>, val texts: Box<List<String>>, val numbers: Box<List<Int>>)

@Serializable
private sealed interface Shape {
    @Serializable @SerialName("dot") data class Dot(val tint: Tint) : Shape
    @Serializable @SerialName("group") data class Group(val parts: List<Shape>) : Shape
}

private data object ProbeError : OperationError {
    override val code = WireErrorCode.NotFound
    override val message = "No probe"
}

private object ProbeErrors : ErrorType<ProbeError>(ProbeError::class, "probe", WireErrorCode.NotFound)

private object Probes : OperationFamily<ProbeError>(ProbeErrors, since = 1) {
    val Watch = view("probe.watch", String.serializer(), ListSerializer(String.serializer()), ListSerializer(String.serializer()), Capability.Device)
    val Stream = run("probe.run", String.serializer(), Shape.serializer(), Capability.Device)
    val Read = deviceCall("probe.read", String.serializer(), Boolean.serializer(), Capability.Device)
    val Changed = event("probe.changed", Int.serializer().nullable, Capability.Device)
}
