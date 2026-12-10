---
title: "Runs and decisions in the Session log"
description: "Every run writes durable start and end boundaries, answered Approvals and questions are logged as decisions, positions never repeat, and clients that don't tolerate new entry types get placeholders."
---

Status: Accepted

Builds on [ADR 0046](0046-agent-owns-harness.md): the Session log is canonical across harnesses, so it must say which harness ran when, what was decided, and keep its positions stable.

## Context

Runs existed only as live AG-UI events: after a restart the log could not tell which harness produced a span, whether a run finished, or who allowed a tool call. Truncating a silent Routine run reused positions, so `after` cursors and handoff positions could point at different entries. Old clients decode entry types strictly and fail on ones they don't know.

## Decision

**Run boundaries.** Every run, built-in or external and whatever started it (user, Routine, Sub-agent wake, Workflow, Task, report), writes `run_started` (run id, kind, connection id, native session reference, model, instructions digest when known) and `run_ended` (completed, cancelled or failed with a message, usage when known). At startup a run without its end gets `run_ended` failed "interrupted". Model history ignores both.

**Decisions.** An answered Approval, question form, harness prompt or sign-in writes `interaction_resolved` (request id, summary, decision, answering Device, authority Kinuvo or Harness), relayed Sub-agent requests included. Pending interactions stay live-only.

**Positions never repeat.** Truncating leaves a `discarded` entry per dropped position, so every new entry lands after any position ever issued. Existing files need no migration.

**Richer tool entries.** Tool calls and results may carry `kind`, `exitCode` and `files`, filled from ACP tool updates; handoffs show the exit code. An external harness's compaction becomes a `harness_compacted` Notice.

**Harness options.** A Session keeps option choices per connection (`harnessOptions`), set one at a time and validated against the options the connection offers, applied live to an open harness session or on its next prompt. Configure can clear the Session's connection explicitly.

**Wire compatibility.** Clients advertise `tolerantEntries` when connecting. For others the Server swaps entry types they may not know (this ADR's, `context_handoff` and unknown ones) for empty `context` entries, keeping positions. The tolerant readers of ADR 0046 ship before Servers that write these entries.

## Consequences

Bindings and cursors can be derived from the log. Logs grow by a placeholder per discarded entry. Auto-allowed tool calls leave no decision, since nothing was asked.
