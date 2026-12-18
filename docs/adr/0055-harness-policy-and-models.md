---
title: "Harness, policy and models"
description: "Our own loop over a ModelClient port, migrated with parity gates; one policy engine keeping today's approval semantics, enforced per harness only through proven pre-execution gates; native Claude Code and Codex adapters; the kernel Models service."
---

Status: Proposed

Refines the harness and policy parts of [ADR 0050](0050-target-architecture.md), keeping archived ADR 0049's runner seam. Adapters become plugins ([0054](0054-plugin-host.md)); Remote's transport is in [0053](0053-http-gateway.md).

## Context

The built-in harness runs Koog graph strategies for chat, Routines and Reflection. Tool calls are decided in three places: `ApprovalPolicy`, an ACP auto-approve callback and a fixed mode table. A harness's permission callback sees only what the harness asks: Claude Code settles reads and its allow rules first, and Codex asks only about commands and patches.

## Decision

**Run model.** `harness/api` owns runs, turns, items, approval requests and Sub-agent spawns; adapters report `HarnessEvent`s and the `SessionRunner` owns run boundaries.

**`ModelClient`** is a `harness/api` port that lists models and streams one request as events, in our own message and `ToolSpec` types. Retries happen only before visible output or from a resume point the provider proves, never for auth, quota or billing failures. Koog stays behind one adapter.

**Built-in loop.** A reducer and driver: prompt from the log under the Model profile, stream, gate and run tool calls, commit, drain steering, stop at the step limit or Tool-call budget. Compaction and Result limits are steps; spans come from the injected tracer.

**One policy engine.** The kernel's `Policy` decides every tool call from any harness, preserving today's semantics in this order:

1. A Deny rule, including the built-in ones and blocked shell commands, means deny.
2. The Tool scope means deny, including scope ceilings inherited from a parent or a Routine.
3. A mandatory ask means ask, with allow once and deny only. Mandatory asks are an action marked always-ask, a scope that must ask, and an MCP tool's own "requires approval" or the owner's `approval: ask` on its server.
4. Strict means ask.
5. Each action's Risk is compared with the tolerance, as capped by the scope. A Trust rule lifts only actions whose Risk floor is within the tolerance. A Trust match never removes a mandatory ask or a floor.

Unattended runs skip a call whose ask times out. Kinuvo's own tools are decided only by the binding-scoped KinuvoMCP that runs them, never trusted by name.

**Enforcement per harness.**

- An adapter declares, per tool or category, whether every call reaches `Policy` before it executes: a proven pre-execution gate. Anything ungated is disabled through the harness's own configuration.
- If the remaining tools can't be enforced for the Session's settings, admission fails with the reason. The check reruns at turn start, on resume and on any settings or configuration change.
- A Remote submission carries the originating Session's constraints (Deny rules, Tool scope, tolerance, mandatory asks). The remote Server applies them as a ceiling over its own and confirms enforcement, or admission is refused.
  - The grant-scoped HTTP operations confirm the exact ceiling before creation and sending. Creation commits the ceiling with grant ownership; it remains in durable Session settings and cannot be removed by later configuration. A changed ceiling requires a new Session. Trust rules remain on their own Server. Native children inherit the ceiling; external children are refused until they can enforce it.
  - MCP App callbacks and background Reflection use the stored Session ceiling. Reflection omits excluded tools and denies calls needing Approval during unattended execution. Inheriting settings does not make an ordinary child Hidden.
  - Ceiling-bearing Sessions cannot create or update Tasks or Reminders, save, start or retry Workflows, or create, update, resume or start Routines: those automations do not yet persist inherited ceilings. Existing Routine runs in a constrained Session still intersect its ceiling, including Auto approvals. Live voice and KinuvoMCP use that Session's normal tool gate.
  - Built-in targets enforce the ceiling through Policy. External targets qualify only when every tool category is proven disabled. The transport conformance suite exercises every enabled category, including unconditional Deny and scope refusal. Production Remote uses the confirmed view path of ADR 0053 step 7E. Transport activation depends on this enforcement handshake; a refused or mismatched confirmation prevents admission.
- Native modes are derived from the policy and never grant more. Clients are offered only the tolerances and settings the adapter can honour.

**Adapters.** Claude Code over stream-json, Codex over app-server, ACP for the long tail, and Kinuvo Remote over the gateway operations of 0053, through a narrow Remote transport port in the plugin API whose SDK-backed implementation the host injects. Every adapter, Remote and ACP included, is activated (and a native one's ACP preset removed) only after passing the policy conformance suite: every category gated or disabled, Strict, scope ceilings, mandatory asks, Deny rules.

**`Models` service.** The kernel serves one-shot requests without a Session:

- **Purpose.** Each request names its purpose (title, Workflow model step, Reflection), which selects the model: an explicit provider and model the caller carries (a Workflow step's override), else an optional utility model the owner sets for that purpose, else the Agent's own.
- **Privacy.** Content of a Hidden Session goes only to the model its Session pinned.
- **Access and usage.** A provider, an override's included, is used only if the Agent may use it; usage is attributed to the Agent, Session and purpose.
- **Titles.** Model titles fall back to today's derivation.

## Consequences

Every harness gets the same decisions and records, or doesn't run tools it can't gate, so some offer fewer tolerances. Native adapters follow CLIs we don't control: contract tests pin a version, a live suite checks newer ones.

## Migration

1. **`ModelClient`** (done). Add `ModelClient` and its adapter beside today's graph seam. Providers expose both.
   - A request carries the model ID, instructions, the history as `SessionEntry`s and `ToolSpec`s, plus temperature and output-token overrides. Events are text and reasoning deltas, whole reasoning items, complete tool calls, and one terminal `Finished` (reason, usage) or `Failed` (`ModelError`). `complete` collects a stream and raises the `ModelError` through Arrow `Raise`.
   - `KoogModelClient` in `harness/builtin` adapts an `AgentModel`. It reuses `SessionMessages`, so prompts match the graph's; it assembles tool calls from partial deltas, keyed by index or ID. It lists models through the provider's own list (`ModelSource.models`). It classifies failures with the executor's retry rule before the provider's friendlier message. Retries remain the executor's, before visible output and never for auth or quota.
   - `ModelSource.client` defaults to the adapter, so every provider has one with no rewrite. `NativeHarness.modelClient` returns the client for a `ModelSelection`. The Server has no Koin graph, so this is the seam callers use.
2. **Chat** (done). Move chat to the new loop, gated on `HarnessContractTest` parity.
   - `ChatLoop` in `harness/builtin` runs every built-in chat turn on the Agent's `ModelClient`: each step loads the request from the log (draining steering), compacts it if needed, streams, runs tool calls through the `ToolGate`, and ends at the answer, the step limit or the Tool-call budget, with today's small-model guards. Routines and Reflection stay on the graph.
   - Requests are Session entries: Result limits replace a result's output, prompt notes are `Context` entries, and the adapter sends history as given. Like Koog's agents, it sends calls and results of tools a request doesn't offer as text.
   - Compaction is a step that summarizes through the same client in bounded chunks, with Koog's summary request; unlike the graph, the request carries the Agent's instructions.
   - Usage is measured per request from the stream and `TokenUsageCapture`. Spans come from a `RunTrace` the tracer opens per run: `invoke_agent`, `chat` and `execute_tool`, without payloads.
3. **Routines** (done). Move Routine turns, gated on parity in Routine tests: gather, decide, deliver, quiet runs.
   - A Routine turn logs its message, runs `ChatLoop`, decides its outcome from the closing reply and delivers it. The graph chat and Routine strategies, the Session feature and graph Compaction are gone; Reflection still runs `ToolLoop` on the graph.
4. **Reflection and `Models`** (done). Add the `Models` service; move Reflection and the Workflow model step, override included, onto it with parity gates.
   - `Models` in `harness/api` chooses a `ModelChoice` (Agent, selection, client) for a `ModelUse` (purpose, Agent, Session, explicit model) and completes one request without tools. `KernelModels` in the Server serves it: explicit model, else the Reflection model the owner set, else the Agent's own; a Hidden Session keeps its pinned model.
   - Reflection runs each stage on its own small loop over the chosen client, with the graph's guards: canonical repeated failures, similar searches, 50 requests and calls per stage. The Workflow model step completes through `Models` with its system text as a `Context` entry. `ToolLoop`, the Reflection strategy, Koog tracing and the scratch-Session completion are gone.
   - One-shot usage goes to a log line naming its use; no title is model-made yet.
   - The Reflection fallback to the Agent's own model and the Hidden Session branch skip the readiness check, as before.
5. **Graph removal** (done). Delete the graph strategies, Koog's features in `harness/builtin` and the scratch-Session completion. The graph, its strategies and Koog's agent features were already gone by step 4; this step dropped the unused `agents-features-opentelemetry` dependency, stale doc comments naming the graph, and added a Konsist rule confining `ai.koog.agents` graph, strategy and feature imports to `KoogModelClient` and the provider modules.
6. **Policy engine.** Add `Policy` with today's `ApprovalPolicy` tests unchanged; route ACP requests through it; add gate declarations, admission checks and derived modes.
   - Done: `Policy` in `server/core` is the engine (`ApprovalPolicy` remains its alias), deciding built-in tool calls as before and external ones through `HarnessPolicy`, a `harness/api` port that replaces the ACP auto-approve callback. An external call's category and risk are the harness's own claims, so it is assessed as High risk that no Trust rule lifts: it runs only under Full, as before. Its shell command, from a `command` subject or the tool call's raw input (an `sh`, `bash` or `zsh -c` argv is reduced to its script), meets the Deny rules and built-in blocks under any tolerance. Shell Deny rules match the command as written, with quotes resolved, normalized argv and exactly extracted nested commands. Any literal program invocation is checked, including unknown programs, script files and build runners; it then follows the normal Risk and tolerance decision. Known evasion forms (inline code, stdin or descriptor scripts, expansions and executors whose nested command cannot be extracted exactly), or commands that cannot be decoded, are asked about, or refused when any shell Deny rule exists. Script-file, build-runner and program contents are not inspected. Tool scope and sandboxing provide the actual containment. A narrowed Tool scope refuses external calls. A denied request is answered with the harness's reject-once option and leaves a Session Notice with the reason, without the call's arguments.
   - Not yet enforceable for external calls: identity-based Deny rules and mandatory asks (a scope's `ask` list, an MCP server's `approval: ask`), since external calls carry no stable tool identity. Identity is never inferred from a call's title. Admission checks must refuse a Session whose required restrictions can't be enforced this way.
   - Gate declarations and admission are implemented: each adapter declares every tool category gated, disabled through verified adapter configuration, or unproven. Missing categories are unproven. The built-in harness declares its `ToolGate`; ACP remains unproven and refuses admission, with a Session Notice, before opening, resuming or starting a turn. Settings changes recheck admission; connection and registration changes cannot replace an open execution and are checked again at turn start. Anonymous external calls refuse identity-based Deny rules, narrowed scopes and mandatory asks, including inherited scopes and MCP server asks.
   - The preset permission table is removed. Only modes preserving every gate qualify, under every tolerance; bypass and unknown modes never qualify. Catalog options and `policyTolerances` advertise what can be enforced, and the composer uses those tolerance choices. No current ACP preset offers an enforceable mode, including `acceptEdits`, so none is activated.
   - `PolicyConformance` in `testing/server-testing` supplies reusable category, Strict, scope-ceiling, mandatory-ask and Deny scenarios with an adapter turn driver. Activation also requires a successful allowed execution for every enabled category; Deny rules and scope exclusions refuse without an Approval even when the driver would approve. Built-in turns pass; ACP proves refusal before process launch and fails the activation gate. Remaining: proven native gates or verified tool disablement for ACP/native adapters (step 8). Remote constraint propagation, enforcement confirmation and production activation are complete (0053 7E).
7. **Runner ownership.** Cut built-in and external terminal ownership over to the `SessionRunner` (ADR 0049 5b–5c), then its 5d convergences, and only then remove `prompt()`.
8. **Native adapters.** Claude Code, then Codex, each behind the conformance suite, then remove its preset.
9. **Plugins.** Package the adapters, Remote included, as plugins once the streaming contract exists.
