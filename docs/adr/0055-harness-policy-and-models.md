---
title: "Harness, policy and models"
description: "Our own loop over a ModelClient port, migrated with parity gates; one policy engine keeping today's approval semantics, enforced per harness only through proven pre-execution gates; native Claude Code and Codex adapters; the kernel Models service."
---

Status: Proposed

Refines the harness and policy parts of [ADR 0050](0050-target-architecture.md). It keeps the runner seam of archived ADR 0049. Adapters become plugins ([0054](0054-plugin-host.md)). Remote's transport is in [0053](0053-http-gateway.md).

## Context

The built-in harness runs Koog graph strategies for chat, Routines and Reflection. Tool calls are decided in three places: `ApprovalPolicy`, an ACP auto-approve callback and a fixed mode table. A harness's permission callback sees only what the harness asks: Claude Code settles reads and its allow rules first, and Codex asks only about commands and patches.

## Decision

**Run model.** `harness/api` owns runs, turns, items, approval requests and Sub-agent spawns. Adapters report `HarnessEvent`s, and the `SessionRunner` owns run boundaries.

**`ModelClient`.**

- `ModelClient` is a port in `harness/api`: it lists models and streams one request as events, in our own message and `ToolSpec` types.
- Retries happen only before any output is visible, or from a resume point the provider proves. They never cover auth, quota or billing failures.
- Koog stays behind one adapter. Providers move to native clients when that is simpler.

**Built-in loop.** A reducer plus a driver: build the prompt from the log under the Model profile, stream, gate each tool call, run the allowed calls, commit, drain steering, and stop at the step limit or the Tool-call budget. Compaction and Result limits are steps. Spans come from the injected tracer.

**One policy engine.** The kernel's `Policy` decides every tool call from any harness, preserving today's semantics in this order:

1. A Deny rule, including the built-in ones and blocked shell commands, means deny.
2. The Tool scope means deny, including scope ceilings inherited from a parent or a Routine.
3. A mandatory ask means ask, with allow once and deny only. Mandatory asks are an action marked always-ask, a scope that must ask, and an MCP tool's own "requires approval" or the owner's `approval: ask` on its server.
4. Strict means ask.
5. Each action's Risk is compared with the tolerance, as capped by the scope. A Trust rule lifts only actions whose Risk floor is within the tolerance. A Trust match never removes a mandatory ask or a floor.

Unattended runs treat an unanswered ask as a skipped call after the Routine timeout. Kinuvo's own tools are decided only by the binding-scoped KinuvoMCP that runs them. A harness's request about a tool with a Kinuvo name is not trusted by name.

**Enforcement per harness.**

- An adapter declares, for each tool or category the harness can run, whether every call reaches `Policy` before it executes. That is a proven pre-execution gate.
- Anything without a gate is disabled through the harness's own configuration.
- If the tools that remain can't be enforced for the Session's settings, Session admission fails with the reason.
- The check runs again at turn start, on resume and on any settings or configuration change.
- Native modes are derived from the policy and never grant more. Clients are offered only the tolerances and settings the adapter can honour.

**Adapters.** Claude Code over its stream-json protocol, Codex over app-server, Kinuvo Remote over the gateway operations of 0053, and ACP for the long tail. A native adapter is activated, and its ACP preset removed, only once it passes the policy conformance suite: every tool category either gated or disabled, Strict, scope ceilings, mandatory asks and Deny rules.

**`Models` service.** The kernel serves one-shot requests without a Session:

- **Purpose.** Each request names its purpose (title, Workflow model step, Reflection). The purpose selects the model: the Agent's own, or an optional utility model the owner sets for that purpose.
- **Privacy.** Content of a Hidden Session goes only to the model its Session pinned.
- **Access.** A provider is used only if the Agent may use it.
- **Usage.** Usage is attributed to the Agent, the Session and the purpose.
- **Titles.** Model titles fall back to today's derivation.

## Consequences

Koog shrinks to one adapter. Every harness gets the same decisions and records, or doesn't run tools it can't gate, so some offer fewer tolerances. Native adapters follow CLIs we don't control: contract tests pin a tested version, and a live suite checks newer ones.

## Migration

1. **`ModelClient`.** Add `ModelClient` and its adapter beside today's graph seam. Providers expose both.
2. **Chat.** Move chat to the new loop, gated on `HarnessContractTest` parity.
3. **Routines.** Move Routine turns, gated on parity in Routine tests: gather, decide, deliver, quiet runs.
4. **Reflection and `Models`.** Add the `Models` service, then move Reflection and the Workflow model step onto it with parity gates. Reflection stops using `prompt()`.
5. **Graph removal.** Delete the graph strategies, Koog's features in `harness/builtin` and the scratch-Session completion.
6. **Policy engine.** Add `Policy` with today's `ApprovalPolicy` tests carried over unchanged. Route ACP permission requests through it, add per-adapter gate declarations and admission checks, and derive modes.
7. **Runner convergence.** Finish ADR 0049's convergences and remove `prompt()`.
8. **Native adapters.** Claude Code, then Codex, each behind the conformance suite, then remove its preset.
9. **Plugins.** Package the adapters, Remote included, as plugins once the streaming contract exists.
