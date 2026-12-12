# Plugins

One module per plugin; `cua` is the desktop Computer driver. Hosts register plugins: `server/jvm` for desktop and CLI, `server/embedded` for phones.

- Format 2 ([ADR 0054](../docs/adr/0054-plugin-host.md)): implement `kinuvo.server.plugin.format2.Plugin`. Declare contributions, settings and access in its `Manifest`, answer envelopes in `handle`, and reach the kernel only through `Ports` (allow-listed HTTP, named secrets). Hosts list these as in-process plugins (`sharedInProcessPlugins`). `ntfy` and `firecrawl` use it.
- Format 1: the remaining plugins implement `ServerPlugin`; each member goes once its last user moves to format 2.

- Depend on `server/plugin-api` and `protocol` only. Reach secrets through the host keychain and persist through `PluginStorage`.
- Declare what the plugin contributes and needs in its manifest; the host grants access.
- [ADR 0050](../docs/adr/0050-target-architecture.md) turns the plugin API into one language-neutral contract shared by Kotlin and WASM plugins, with admin-approved capability manifests. Server features move here as first-party plugins.
- Tests: `./gradlew :plugins:<name>:jvmTest` (`:test` for JVM-only modules).
