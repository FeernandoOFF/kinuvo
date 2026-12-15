package kinuvo.harness.builtin

import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.features.opentelemetry.feature.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import java.util.concurrent.TimeUnit
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.batchSpanProcessor
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.export.toOtelKotlinSpanExporter
import io.opentelemetry.exporter.logging.otlp.internal.traces.OtlpStdoutSpanExporterBuilder
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.data.StatusData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.RunId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.util.logging.FileHandler
import java.util.logging.Formatter
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.Filter

actual fun localTracing(traces: Path): AgentTracing = FileTracing(traces)

@OptIn(io.opentelemetry.kotlin.ExperimentalApi::class)
class FileTracing(private val traces: Path, private val limit: Int = 4 * 1024 * 1024) : AgentTracing {
    private var sink: FileHandler? = null
    private var exporter: SpanExporter? = null
    private var closed = false

    @Synchronized
    private fun exporter(): SpanExporter {
        check(!closed) { "Tracing is closed" }
        return exporter ?: run {
            val directory = Paths.get(traces.toString())
            if (directory.fileSystem.supportedFileAttributeViews().contains("posix")) {
                val permissions = PosixFilePermissions.fromString("rwx------")
                Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(permissions))
                Files.setPosixFilePermissions(directory, permissions)
            } else Files.createDirectories(directory)
            val handler = FileHandler(directory.resolve("spans-%g.jsonl").toString(), limit, 4, true).apply {
                encoding = "UTF-8"
                formatter = object : Formatter() {
                    override fun format(record: LogRecord) = record.message + "\n"
                }
                filter = Filter { it.level == Level.INFO && it.thrown == null }
            }
            val logger = Logger.getAnonymousLogger().apply {
                useParentHandlers = false
                level = Level.ALL
                addHandler(handler)
            }
            sink = handler
            // The pinned SDK exposes custom output through this builder; JSON encoding stays in OTel.
            OtlpStdoutSpanExporterBuilder(logger).build().also { exporter = it }
        }
    }

    /** The shared file exporter, without payloads, messages, events or links; shutting it down leaves the file open. */
    private fun privateExporter(): SpanExporter {
        val delegate = exporter()
        return object : SpanExporter {
            override fun export(spans: Collection<SpanData>) = delegate.export(spans.map { span ->
                object : SpanData by span {
                    override fun getAttributes(): Attributes = span.attributes.toBuilder().removeIf { it.key !in traceAttributes }.build()
                    override fun getStatus(): StatusData = StatusData.create(span.status.statusCode, "")
                    override fun getEvents() = emptyList<io.opentelemetry.sdk.trace.data.EventData>()
                    override fun getLinks() = emptyList<io.opentelemetry.sdk.trace.data.LinkData>()
                }
            })
            override fun flush() = delegate.flush()
            override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
        }
    }

    override fun run(agentId: AgentId, sessionId: SessionId, runId: RunId, kind: RequestKind): RunTrace {
        val resource = Resource.getDefault().merge(Resource.create(Attributes.builder()
            .put("service.name", "kinuvo").put("service.version", "unknown")
            .put("kinuvo.agent.id", agentId.value).put("kinuvo.session.id", sessionId.value)
            .put("kinuvo.run.id", runId.value).put("kinuvo.request.kind", kind.name).build()))
        val provider = SdkTracerProvider.builder().setResource(resource).addSpanProcessor(SimpleSpanProcessor.create(privateExporter())).build()
        val tracer = provider.get("kinuvo")
        return object : RunTrace {
            override fun start(name: String, parent: TraceSpan?, attributes: Map<String, Any>): TraceSpan {
                val builder = tracer.spanBuilder(name)
                val parentSpan = (parent as? OtelSpan)?.span
                if (parentSpan != null) builder.setParent(Context.root().with(parentSpan)) else builder.setNoParent()
                return OtelSpan(builder.startSpan()).also { span -> attributes.forEach { (key, value) -> span.set(key, value) } }
            }

            override fun close() { provider.shutdown().join(10, TimeUnit.SECONDS) }
        }
    }

    private class OtelSpan(val span: Span) : TraceSpan {
        override fun set(key: String, value: Any) {
            when (value) {
                is Int -> span.setAttribute(key, value.toLong())
                is Long -> span.setAttribute(key, value)
                is List<*> -> span.setAttribute(AttributeKey.stringArrayKey(key), value.map { it.toString() })
                else -> span.setAttribute(key, value.toString())
            }
        }

        override fun end(error: String?) {
            if (error != null) {
                span.setAttribute("error.type", error)
                span.setStatus(StatusCode.ERROR)
            }
            span.end()
        }
    }

    override fun install(context: GraphAIAgent.FeatureContext, agentId: AgentId, sessionId: SessionId, runId: RunId, kind: RequestKind) {
        val privateExporter = privateExporter()
        context.install(OpenTelemetry) {
            setServiceInfo("kinuvo", "unknown")
            setVerbose(false)
            setShutdownOnAgentClose(true)
            addResourceAttributes(mapOf("kinuvo.agent.id" to agentId, "kinuvo.session.id" to sessionId,
                "kinuvo.run.id" to runId, "kinuvo.request.kind" to kind.name))
            addSpanProcessor {
                val processor = batchSpanProcessor(privateExporter.toOtelKotlinSpanExporter())
                object : SpanProcessor by processor {
                    // OTel Kotlin 0.3.0 cancels the batch worker at shutdown without draining it.
                    override suspend fun shutdown(): OperationResultCode = withContext(NonCancellable) {
                        try { processor.forceFlush() } finally { processor.shutdown() }
                    }
                }
            }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try { exporter?.shutdown() } finally { sink?.close() }
    }
}

private val traceAttributes = setOf(
    "gen_ai.operation.name", "gen_ai.provider.name", "gen_ai.agent.id", "gen_ai.conversation.id",
    "gen_ai.request.model", "gen_ai.response.model", "gen_ai.response.finish_reasons",
    "gen_ai.usage.input_tokens", "gen_ai.usage.output_tokens", "gen_ai.output.type",
    "gen_ai.tool.name", "gen_ai.tool.type", "gen_ai.tool.call.id", "koog.tool.call.status", "error.type",
    "koog.event.id", "koog.node.id",
)
