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

**Decisions.** An answered Approval, question form, harness prompt or sign-in writes `interaction_resolved` (request id, tool call, summary, decision, answering Device, authority Harness for a harness's own approval prompt and Kinuvo otherwise) where the answer is released, before the tool resumes; Team and relayed Sub-agent answers included. Pending interactions stay live-only.

**Positions never repeat.** Truncating rewrites the dropped span in one write: conversation entries become `discarded`, while run and decision records, Details and kept Settings stay where they are, so every new entry lands after any position ever issued. Catch-up and history windows count only entries a client shows. Existing files need no migration.

**Richer tool entries.** Tool calls and results may carry `kind`, `exitCode` and `files`, filled from ACP tool updates; handoffs show the exit code. An external harness's compaction becomes a `harness_compacted` Notice.

**Harness options.** A Session keeps option choices per connection (`harnessOptions`), set one at a time by a management Device, validated against the options the connection offers and, for modes, the Session's Risk tolerance; it is saved only once an open harness session took it, and otherwise applied on the next prompt (failures become a Notice). Configure can clear the Session's connection explicitly. Lowering the Risk tolerance clamps a saved mode to the preset's mode for it, or its strictest; when no safe mode exists (a custom harness) the mode is dropped and, since the native session can't be told to reset it, the Server replaces that native session: it forgets its reference durably before saving the settings, closes the old execution, opens a fresh one and adds a `harness_session_restarted` Notice. The fresh session's first prompt carries a context handoff of the Session log, sent once. This is refused while a run is active, and run admission waits for it.

**Wire compatibility.** Clients advertise `tolerantEntries` when connecting. For others the Server swaps entry types they may not know (this ADR's, `context_handoff` and unknown ones) for empty `context` entries, keeping positions. The tolerant readers of ADR 0046 ship before Servers that write these entries.

## Consequences

Bindings and cursors can be derived from the log. Logs grow by a placeholder per discarded entry. Auto-allowed tool calls leave no decision, since nothing was asked.
