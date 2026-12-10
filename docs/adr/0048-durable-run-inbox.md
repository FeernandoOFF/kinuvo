---
title: "Durable run inbox"
description: "Each Session's queued messages, owed Sub-agent results and Stop pause are journalled and delivered at least once, never twice once logged."
---

# Durable run inbox

Every Session, built-in or external, has one run inbox: queued messages, steering for the run in flight, a pending Sub-agent wake, the Sub-agent results it is still owed and whether delivery is paused. External harnesses take queued messages the same way built-in ones do, as a turn each once the harness is idle with nothing to answer, and a lost or closed external Session keeps its queue until it is resumed.

The durable part is journalled beside the Session log as `agents/<agent>/sessions/<session>.runinbox.json`: queued messages (what was sent, as which kind of run, under the id clients know), owed results as `<child session>:<turn>` keys, and `stopped`, the pause a Stop sets. A record is written only when it changes and deleted once it holds nothing queued or owed. Deleting a Session deletes its record for good.

Delivery is a claim and an ack. Taking a message marks it claimed in the journal; it is removed only after its run ended (and so logged it) or after it was failed to its client with a `RunError`. An owed result is forgotten once a `ToolReport` in the log carries it or an `agents_wait` returned it.

At startup, after interrupted runs are sealed and orphaned tool calls answered, each record is restored as written, then settled against its Session log: a claim whose user message is logged (under its submission id, or after a `RunStarted` with its run id) is dropped, any other claim goes back to the front of the queue, and owed results already reported are forgotten. Owed results of children that ended meanwhile wake the parent again, unless it was stopped; keys with no such child are pruned. A record that fails to load or restore is logged and skipped. Restored messages are prepared when delivered; one whose model or attachments aren't ready yet stays queued and is retried when capabilities change, and any other failure reaches its client as a `RunError`.

So a queued message is delivered at least once and never silently lost; it is delivered twice only if the Server died after its run started and before its user message was logged. A Stop pauses the queue durably, and an explicit turn resumes it. Stop and admission are serialized, so a message the Stop raced is either running (and stopped) or still queued.
