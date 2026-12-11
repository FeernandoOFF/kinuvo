---
title: "Harness, policy and models"
description: "Our own run model and built-in loop over a ModelClient port with Koog behind one adapter, one policy engine for every tool call, harness modes derived from it, native Claude Code and Codex adapters, Kinuvo Remote over the HTTP gateway, ACP for the long tail, and the kernel Models service."
---

Status: Proposed

Refines the harness and policy parts of [ADR 0050](0050-target-architecture.md). It keeps the `SessionRunner` seam of archived ADR 0049 and the log records of ADR 0047. Adapters other than the built-in one are plugins ([0054](0054-plugin-host.md)). The Remote adapter uses [0053](0053-http-gateway.md).

## Context

The built-in harness is a Koog graph agent: `chatStrategy`, `routineStrategy` and `reflectionStrategy` run in an `AIAgent` with `ToolLoopFeature` and `SessionFeature`. `AgentModel` is made of Koog types, and `harness/builtin` exports Koog as `api`. Every provider wraps a Koog `LLMClient` in `RetryingLLMClient`.

Claude Code and Codex run through the npm ACP adapters, and their modes come from a fixed table in `HarnessPresets`. Tool calls are decided in three places:

- `ApprovalPolicy.decide` for Kinuvo tools;
- `RunComposer.autoApproveHarness` for ACP permission requests;
- mode clamping.

The Workflow model step runs a full native run in a scratch Session to make a single model request. Titles are the first 60 characters of the first message.

## Decision

**Run model.** `harness/api` owns Kinuvo's vocabulary: run, turn, item (message, reasoning, tool call, tool result, interaction), approval request, and Sub-agent spawn. Adapters report through `HarnessEvent` (`TurnStarted`, `Output`, `Commit`, `TurnTerminal`, `Background`, `Lost`), and the `SessionRunner` owns run boundaries. ADR 0049's 5d convergences finish here: `prompt()` and `PromptBridge` go away.

**`ModelClient`.**

```kotlin
interface ModelClient {
    suspend fun models(): List<ModelInfo>
    fun stream(request: ModelRequest): Flow<ModelEvent>   // text, reasoning and tool-call deltas, tool calls, usage, end(stopReason)
}
```

- `ModelRequest` holds our own message, part and `ToolSpec` types, plus parameters such as reasoning effort, maximum tokens and response format.
- `RetryingModelClient` retries transient failures (429, 5xx, resets) with an Arrow `Schedule`, and never retries auth, quota or billing failures.
- `KoogModelClient` in `providers/koog` is the only place Koog remains. The Codex Responses, LiteRT and Apple clients start behind it and move to native `ModelClient`s when that is simpler.

**Built-in loop.**

- `harness/builtin` becomes a reducer `(LoopState, LoopEvent) -> (LoopState, effects)` plus a small driver. The steps are: build the prompt from the log under the Model profile, stream the model, gate each tool call, run the allowed calls, commit items through `RunStore`, drain steering at safe points, and stop at the step limit or the Tool-call budget.
- Compaction and Result limits are steps of the loop.
- A Routine turn is a normal turn with a Routine prompt, run by the Workflows plugin.
- Spans for run, turn, model call and tool call come from the injected tracer, replacing Koog's OpenTelemetry feature.

**One policy engine.** `Policy.decide(ToolCallRequest): Decision` in the kernel decides every tool call, from any harness. The request carries the Agent, Session settings, run kind, tool identity, category (Kinuvo, MCP, shell, file edit, file read, web, other) and arguments. The decision is `Allow`, `Ask(options)` or `Deny(reason)`, applied in this order:

1. A Deny rule, including the built-in ones, means `Deny`.
2. A tool outside the Tool scope means `Deny`.
3. A declared requirement to ask, such as the MCP tool's own "requires approval" or the owner's `approval: ask` on its server, means `Ask` with allow once and deny only. Risk tolerance and Trust rules never skip it.
4. Risk comes from `assess(args)`, with shell commands parsed per command. A Risk within the Risk tolerance means `Allow`.
5. A matching Trust rule means `Allow`.
6. Otherwise `Ask`.

An unattended run (Routine, Workflow) treats an `Ask` that times out as a skipped call. An adapter turns every harness-native permission request into a `ToolCallRequest`: an ACP `request_permission`, Claude Code's `can_use_tool`, or a Codex approval request. Calls to Kinuvo's own MCP tools were already decided when KinuvoMCP ran them, so they pass.

**Harness modes are derived.** Each adapter declares its native modes and, for each one, the categories and Risk it lets through without asking. The engine picks the most permissive mode in which everything let through would also get `Allow`, with the Session's Deny rules and declared requirements taken into account. A mode that bypasses asking is never chosen while any Deny rule or ask requirement could apply.

Anything the chosen mode still asks about comes back to the engine. If the harness lets a category through in every mode and cannot route it to us (for example, reads under Strict), the Session refuses that tolerance on that harness and says why. The `riskModes` table and `clampModes` in `HarnessPresets` go.

**Adapters.**

- **Claude Code.** The `claude` CLI over its stream-json input and output with the control protocol the Agent SDK uses: permission requests answered by the engine, interrupt, and user messages sent mid-turn as Steer. Instructions are appended to the system prompt, Kinuvo tools come through KinuvoMCP, and resume uses the native session id.
- **Codex.** `codex app-server` over JSON-RPC: thread start and resume, turns, item events, and command and patch approvals answered by the engine. The approval and sandbox policy is derived as above.
- **Kinuvo Remote.** Uses another Server's HTTP gateway: submit through the runs endpoint and follow the Session view (0053). The run id is returned on send, so source-started turns no longer get mixed into a dispatched run. Access is through an Execution grant token.
- **ACP.** Kept for other agents. The `claude-agent-acp` and `codex-acp` presets are removed.

**`Models` service.** The kernel owns the one-shot model requests: `complete(purpose, request)` and `structured<T>(purpose, request)`, with no Session.

- A purpose picks the model: the Agent's own model, or the Server's utility model when the owner sets one.
- The service applies retries, usage accounting and tracing.
- Users: title generation (a short model title, falling back to today's truncation), the Workflow model step, Reflection through the `models` port, and `models.list`.
- It resolves providers among the model-provider contributions, replacing `RunComposer.completion`'s scratch-Session run and `ModelCatalog`.

## Consequences

- Koog leaves `harness/builtin` and `server/plugin-api`, and a Koog upgrade touches one adapter.
- Every tool call from any harness gets the same decision, Approval card and `interaction_resolved` record.
- Some tolerances become unavailable on some harnesses instead of being silently loosened.
- The native Claude Code and Codex adapters depend on CLI protocols we don't control. Their contract tests pin a tested CLI version, and a live suite checks newer ones.

## Migration

1. **`ModelClient`.** Add `ModelClient`, `RetryingModelClient` and `KoogModelClient`. Providers expose `ModelClient`, and `AgentModel` and `koogExecutor` are deleted.
2. **Built-in chat loop.** Replace `chatStrategy` with the built-in loop, keeping `HarnessContractTest` green. Delete `ToolLoopFeature`, `SessionFeature` and `HistoryCompression`.
3. **`Models` service.** Add the kernel `Models` service. Move Reflection and the Workflow model step onto it and add model titles. Delete `routineStrategy`, `reflectionStrategy` and `RunComposer.completion`. Drop Koog from `harness/builtin`.
4. **Policy engine.** Add `Policy.decide`, replacing `ApprovalPolicy`, `autoApproveHarness` and the ACP `autoApprove` callback. Route ACP permission requests through it, derive modes, and delete `riskModes` and `clampModes`.
5. **Runner convergence.** Finish ADR 0049's 5d steps and remove `prompt()` and `PromptBridge`.
6. **Claude Code adapter** as a plugin, deleting its ACP preset.
7. **Codex adapter** as a plugin, deleting its ACP preset.
8. **Remote adapter** on the gateway (0053 step 5).
9. **Native clients.** Move providers to native `ModelClient`s where Koog adds nothing.
