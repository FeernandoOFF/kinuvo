# Plugins

One module per plugin, each implementing `ServerPlugin` from `server/plugin-api`; `cua` is the desktop Computer driver. Hosts register plugins: `server/jvm` for desktop and CLI, `server/embedded` for phones.

- Depend on `server/plugin-api` and `protocol` only. Reach secrets through the host keychain and persist through `PluginStorage`.
- Declare what the plugin contributes and needs in its manifest; the host grants access.
- [ADR 0050](../docs/adr/0050-target-architecture.md) turns the plugin API into one language-neutral contract shared by Kotlin and WASM plugins, with admin-approved capability manifests. Server features move here as first-party plugins.
- Tests: `./gradlew :plugins:<name>:jvmTest` (`:test` for JVM-only modules).
