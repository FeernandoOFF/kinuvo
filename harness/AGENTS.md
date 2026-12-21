# Harness

Runs Agents; no Server dependencies. `api` holds the execution contracts (`ExecutionFactory`, `ExecutionSession`, and the runner seam: `SessionBinding`, `HarnessEvent`). `builtin` is the built-in harness (KMP), `acp` drives external ACP agents, `remote` drives another Kinuvo Server, `claude-code` drives the `claude` CLI (stream-json over stdio; an adapter with Policy gates proven by `ClaudeCodePolicyConformanceTest`, not yet in any catalog or preset; test: `:harness:claude-code:jvmTest`).

- Every harness passes the shared contract suite, `HarnessContractTest` in `testing/server-testing`. Where a harness legitimately behaves differently, the test marks it `differs:` with the reason; a new difference needs one.
- Each run ends exactly once (one `TurnTerminal` per run id, one `Lost` per connection) and nothing is sent while a lock is held. Adapters keep events in order through one session-owned sender (`EventLane`).
- Koog types stay inside `harness/builtin` and `providers/`. [ADR 0050](../docs/adr/0050-target-architecture.md) replaces the Koog graph agent with our own loop over the `ModelClient` port (`harness/api`; `KoogModelClient` adapts any `AgentModel`, and `NativeHarness.modelClient` serves one per model) and adds native Claude Code and Codex adapters, with ACP kept for the long tail.
- Tests: `./gradlew :harness:api:jvmTest`, `:harness:builtin:jvmTest`, `:harness:acp:jvmTest`, then `./gradlew :testing:server-testing:test --tests '*HarnessContractTest*'`. The live ACP suite reports skipped unless its environment gate is set.
