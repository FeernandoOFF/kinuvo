---
title: "The Agent owns its harness; Sessions can switch it"
description: "Identity, Soul, Memory, Skills and Routines apply on every harness, one Session runner drives every harness through ExecutionSession, the Session log is canonical, and a Session can switch harness with a budgeted Context handoff."
---

Status: Accepted

Supersedes [ADR 0016](0016-external-agent-execution.md) in part: an external harness no longer owns instructions, Soul, Memory or Skills, and an External Agent is no longer a separate kind of Agent. Builds on [ADR 0030](0030-server-owned-tools-and-pending-interactions.md) and [ADR 0033](0033-kinuvo-mcp.md). [ADR 0047](0047-runs-and-decisions-in-the-session-log.md) records runs and resolved decisions in the Session log.

## Context

ADR 0016 registers an external harness as its own Agent whose configuration belongs to that harness, so Soul, Memory, Skills and Routines do not apply and the harness cannot change without a new Agent. The Server also runs two engines: native Sessions and an external coordinator, each with its own queue, steering, Sub-agent wakes, approvals and recovery. Users want one Agent that keeps its character on the built-in harness, Claude Code or Codex, and to move a conversation between them.

T3 Code, Orca, OpenBot and Hermes all keep their own transcript as the truth and treat a harness's native session as a resumable cache. T3 Code switches providers mid-thread: it resumes the target's native thread and sends only what it missed, or starts fresh with a budgeted full handoff, framed as history and listing omitted items that a read tool recovers.

## Decision

**The Agent is Kinuvo's.** Identity, Soul, Memory, Skills and Routines belong to the Agent and apply on every harness. The Server builds the instructions (ACP system prompt slot where supported, otherwise the first prompt) and offers Kinuvo tools through KinuvoMCP. A harness's private tools stay under its own policy.

**One Session runner.** One runner per Session drives every harness through an evolved `ExecutionSession`; the built-in harness is just an adapter, and code branches on capabilities, never on "is this external". Harness capabilities include ACP config options (mode, model, model settings, thought level), not the deprecated session modes.

**The Session log is canonical.** A harness binding is kept per (Session, Harness connection): its native session reference and the transcript position it last saw, derived from the runs recorded in the log ([ADR 0047](0047-runs-and-decisions-in-the-session-log.md)). Sessions from before this have no binding, so their first switch sends a full handoff.

**Switching harness.** The target resumes its native session and gets a delta since its last-seen position, or starts fresh with a full handoff when it has no binding or resume fails. The handoff:

- Covers only entries after the last Context break, and respects Compaction like the built-in history.
- Has a budget of `min(cap, window − used − current input − reserve)`: cap 16k tokens by default, window 128k tokens when unknown, room reserved for the framing and the current input.
- Selects, as T3 Code does, the last user message, the last assistant message, the first user message and the latest tool outcome, then the conversation newest first, then tool activity newest first.
- Renders tool calls, including foreign ones, always as attributed text, with command output truncated to its tail.
- Frames history as context, not a new request or higher-priority instructions. Reasoning, attachments and native tool state are not replayed.
- Lists omitted items by Session position; the `session_history` tool reads them from the calling Session only.
- Appears in the transcript as a Context handoff entry. Like any new Session entry type, it is written only once readers that tolerate unknown entry types (read as `SessionEntry.Unknown`) have shipped.

The built-in harness gets no handoff: it rebuilds from the log every turn.

**Rules.**

- Switching is blocked while a run, pending interaction or background task is active. "Stop and switch" stops the run and keeps the queue.
- Risk tolerance maps, through `HarnessPresets`, to the closest harness option that is equal or stricter; when there is none, the harness asks.
- Sub-agents follow the parent Session's harness override.
- Soul edits reach an external harness at its next compaction or new native session, with an "instructions updated" note.
- Reflection uses the Agent's built-in model; without one it is unavailable.
- Remote Agents (another Server's Agent) are never switchable.
- Switching is hidden on embedded Servers.
- `AgentRegistration` folds into the Agent: the Harness connection and working folder become Agent settings, and a Session can override the connection in Session settings.

## Consequences

One Agent keeps its character across harnesses, and Reflection, Routines and Memory work for every Agent. Switching loses the previous harness's hidden reasoning, private compaction and in-flight tool state; switching back recovers its own native context plus the delta. Long Sessions lose older detail from a handoff unless the harness reads it back. Merging the two engines into one runner comes before the switch itself.
