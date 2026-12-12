# Providers

Model providers: `apple` (on-device Apple models), `codex` (ChatGPT subscription), `koog` (Koog clients and compatibility shims), `litert` (on-device LiteRT models). Each is a `ProviderPlugin` from `server/plugin-api`.

- Koog types (`LLMClient`, `Message`, `StreamFrame`) are the provider contract today and stay inside `providers/` and `harness/builtin`. [ADR 0050](../docs/adr/0050-target-architecture.md) replaces them with the `ModelClient` port. Every `ModelSource` already exposes one through `client`, which adapts its `AgentModel`. Chat, Routines and Reflection still run on the graph.
- Tests: `./gradlew :providers:<name>:jvmTest` (`:test` for JVM-only modules).
