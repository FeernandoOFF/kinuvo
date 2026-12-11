---
title: "ADR archive"
description: "Decisions recorded before the target architecture (ADR 0050). Kept as history; where they conflict with 0050 or later, the newer ADR wins."
---

These ADRs describe how Kinuvo was built up to December 2026. [ADR 0050](../0050-target-architecture.md) replaces most of their structure. Read them for the reasoning behind today's code; follow the active ADRs in `docs/adr/` for new work. Some numbers were used twice.

| ADR | Decision | Status when archived |
|---|---|---|
| [0001](0001-kotlin-toolchain-over-gradle.md) | Kotlin Toolchain (Amper) instead of Gradle | Superseded by 0045 |
| [0002](0002-in-process-scheduler.md) | In-process Scheduler that sleeps until the next Routine | Accepted |
| [0003](0003-multiplatform-core-with-repositories.md) | Multiplatform core with domain repositories over files | Accepted |
| [0004](0004-knowledge-as-native-notes-with-conventions.md) | Knowledge as native notes, with the user's conventions | Accepted |
| [0005](0005-secret-references-resolved-by-the-server.md) | Secret references resolved by the Server, Proton Pass first | Accepted |
| [0006](0006-deterministic-approvals.md) | Deterministic approvals by Risk tolerance | Accepted |
| [0007](0007-mcp-oauth-server-owned-flow.md) | MCP OAuth: Server-owned flow, client-relayed callback | Accepted |
| [0008](0008-pairing-links-and-device-revocation.md) | Pairing links prefill; paired Devices manage access | Accepted |
| [0009](0009-public-access-and-device-credentials.md) | Public access keeps one owner and separates Device credentials | Accepted |
| [0010](0010-computer-use-through-accessibility.md) | Computer use goes through each platform's accessibility interface | Accepted |
| [0011](0011-plugin-manifests-and-host-access.md) | Plugin manifests describe contributions; the host grants access | Accepted |
| [0012](0012-central-tools-and-tool-catalog.md) | One place for tools; a catalog once there are many | Accepted |
| [0013](0013-voice-providers.md) | Voice providers: Device and Server speech pipelines | Accepted |
| [0014](0014-one-config-file.md) | One config file for the Server, one per Agent | Accepted |
| [0015](0015-routine-runs-have-their-own-strategy.md) | Routine runs have their own strategy | Accepted |
| [0016](0016-external-agent-execution.md) | External Agents use Server-owned execution connections | Accepted |
| [0017](0017-shared-screens.md) | Shared Screens for Computer and Browser use | Accepted |
| [0018](0018-on-device-models-with-litert.md) | On-device models with LiteRT-LM | Accepted |
| [0019](0019-client-cache-snapshots.md) | Client cache as per-Server snapshots | Accepted |
| [0020](0020-push-relay.md) | Push relay for APNs and FCM | Accepted |
| [0021](0021-native-ui-with-a2ui.md) | Native UI with A2UI | Accepted |
| [0022](0022-one-markdown-parser.md) | One Markdown parser | Accepted |
| [0023](0023-html-surfaces-and-mcp-apps.md) | HTML Surfaces and MCP Apps | Accepted |
| [0024](0024-image-generation-tool.md) | Image generation through a tool | Accepted |
| [0025](0025-model-tiers-and-tool-scope.md) | Model tiers and tool scope | Accepted |
| [0026](0026-core-tool-registry-and-toolsets.md) | Core tool registry and toolsets | Accepted |
| [0027](0027-tool-result-limits.md) | Tool result limits | Accepted |
| [0028](0028-small-model-answer-flow.md) | Small-model answer flow | Accepted |
| [0029](0029-module-layering-and-standalone-harness.md) | Module layering and standalone harness | Accepted |
| [0030](0030-server-owned-tools-and-pending-interactions.md) | Server-owned tools, Approvals and pending interactions | Accepted |
| [0031](0031-typed-errors-with-arrow.md) | Typed errors with Arrow | Accepted |
| [0032](0032-testing-against-a-real-server.md) | Testing against a real Server | Accepted |
| [0033](0033-kinuvo-mcp.md) | KinuvoMCP | Accepted |
| [0034](0034-sub-agents.md) | Sub-agents | Accepted |
| [0035](0035-teams.md) | Teams | Accepted |
| [0036](0036-workflows.md) | Workflows | Accepted |
| [0037](0037-agent-management-from-chat.md) | Agent management from chat | Accepted |
| [0037](0037-desktop-app-as-login-service.md) | Desktop app as the macOS login service | Accepted |
| [0037](0037-protocol-version-negotiation.md) | Protocol version negotiation | Not recorded |
| [0038](0038-apple-frameworks-plugin.md) | Apple frameworks plugin | Accepted |
| [0039](0039-queued-and-steering-messages.md) | Queued and steering messages | Not recorded |
| [0039](0039-tailcat-transport.md) | Optional Tailcat transport | Superseded by 0040 |
| [0040](0040-tailpocket-transport.md) | TailPocket as the private-tunnel transport | Accepted |
| [0041](0041-kinuvo-aware-prompts.md) | Kinuvo-aware prompts | Accepted |
| [0041](0041-session-inbox.md) | Session inbox | Not recorded |
| [0042](0042-ag-ui-run-events.md) | AG-UI run events | Not recorded |
| [0042](0042-connect-survives-backgrounding.md) | A Connect interaction keeps its run alive while unwatched or backgrounded | Accepted |
| [0043](0043-device-held-live-calls.md) | Device-held live calls | Accepted |
| [0044](0044-artifact-page-state.md) | Artifact page state | Accepted |
| [0045](0045-artifacts-as-mini-apps.md) | Artifacts as mini apps | Accepted |
| [0045](0045-gradle-over-kotlin-toolchain.md) | Gradle instead of the Kotlin Toolchain | Accepted (spike; supersedes 0001) |
| [0046](0046-agent-owns-harness.md) | The Agent owns its harness; Sessions can switch it | Accepted |
| [0047](0047-runs-and-decisions-in-the-session-log.md) | Runs and decisions in the Session log | Accepted |
| [0048](0048-durable-run-inbox.md) | Durable run inbox | Not recorded |
| [0049](0049-session-runner.md) | One Session runner | Accepted |
