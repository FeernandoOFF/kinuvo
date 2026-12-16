package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.protocol.provider.ProviderError
import kinuvo.harness.Agent
import kinuvo.protocol.mcp.McpAppRequest
import kinuvo.protocol.mcp.McpError
import kinuvo.protocol.mcp.McpAppToolRequest
import kinuvo.protocol.session.Attachment
import kinuvo.protocol.session.AttachmentData
import kinuvo.protocol.session.AttachmentError
import kinuvo.protocol.session.AttachmentRef
import kinuvo.protocol.session.UploadAttachmentParams
import kinuvo.protocol.surface.SurfaceError
import kinuvo.protocol.surface.SurfaceImage
import kinuvo.server.artifacts.Artifacts
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.execution.AgentExecution
import kinuvo.server.execution.RemoteSessions
import kinuvo.server.execution.ExecutionService
import kinuvo.server.knowledge.Knowledge
import kinuvo.server.plugin.McpManagement
import kinuvo.server.reflection.ReflectionReview
import kinuvo.server.screens.Computers
import kinuvo.server.tasks.Tasks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext

/** What a route calls on: the services behind every request, shared by all connections. */
class ServerServices internal constructor(
    internal val harness: AgentRuntime,
    val auth: PeerRegistry,
    val admin: Admin,
    val execution: ExecutionService,
    val dispatch: AgentExecution,
    val remoteSessions: RemoteSessions,
    val sessions: SessionService,
    val teams: Teams,
    val routines: RoutineService,
    val workflows: Workflows,
    val browser: BrowserAccess,
    val voice: VoiceService,
    val reflection: ReflectionReview,
    val logins: ProviderLogins,
    val notifications: Notifications,
    val log: SessionLog,
    val knowledge: Knowledge,
    val tasks: Tasks,
    val artifacts: Artifacts,
    val mcp: McpManagement,
    val secrets: Secrets,
    val computers: Computers,
    val settings: ServerSettings,
    private val prepareAttachment: (UploadAttachmentParams) -> UploadAttachmentParams,
    private val onCapabilitiesChanged: () -> Unit,
) {
    fun capabilitiesChanged() = onCapabilitiesChanged()

    /** The store and image preparation refuse a bad file with an IllegalArgumentException or IllegalStateException, worded for the user. */
    context(_: Raise<AttachmentError>)
    suspend fun uploadAttachment(p: UploadAttachmentParams): Attachment = try {
        withContext(harness.sources.dispatchers.default) { harness.attachments.upload(prepareAttachment(p)) }
    } catch (e: CancellationException) { throw e }
    catch (e: IllegalArgumentException) { raise(AttachmentError.Invalid(e.message ?: "Invalid file")) }
    catch (e: IllegalStateException) { raise(AttachmentError.Invalid(e.message ?: "Invalid file")) }

    context(_: Raise<AttachmentError>)
    suspend fun downloadAttachment(ref: AttachmentRef): AttachmentData = try {
        withContext(harness.sources.dispatchers.default) { harness.attachments.download(ref.id) }
    } catch (e: CancellationException) { throw e }
    catch (e: IllegalArgumentException) { raise(AttachmentError.NotFound) }
    catch (e: IllegalStateException) { raise(AttachmentError.NotFound) }

    suspend fun modelCatalog(refresh: Boolean) = harness.modelCatalog(refresh)

    context(_: Raise<ProviderError>)
    fun customEndpoints() = harness.customEndpoints()

    context(_: Raise<McpError>)
    suspend fun appResource(request: McpAppRequest) = harness.appCalls.appResource(request)

    context(_: Raise<McpError>)
    suspend fun appCallTool(agent: Agent, request: McpAppToolRequest) = harness.appCalls.appCallTool(agent, request)

    /** A URL the fetcher refuses is invalid; a failed or unusable response is a failure. */
    context(_: Raise<SurfaceError>)
    suspend fun surfaceImage(url: String): SurfaceImage = try {
        fetchSurfaceImage(url, harness.sources.dispatchers.io)
    } catch (e: TimeoutCancellationException) { raise(SurfaceError.Failed("Image request timed out")) }
    catch (e: CancellationException) { throw e }
    catch (e: IllegalArgumentException) { raise(SurfaceError.Invalid(e.message ?: "Invalid image URL")) }
    catch (e: Exception) { raise(SurfaceError.Failed(e.message ?: "Image request failed")) }
}
