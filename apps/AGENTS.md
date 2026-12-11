# Apps

Thin platform shells: `desktop`, `android`, `android-play`, `ios`, `web`, and `cli` (the `kinuvo` command: a headless Server plus management commands). `android-embedded` and `ios` provide each phone's embedded Server: Android passes `androidEmbeddedServerModule` to `startKinuvo`, iOS calls `startKinuvoWithEmbeddedServer` from the `apps/ios` framework module, and desktop passes its own module. Feature logic lives in `client/`, Server code in `server/`.

[ADR 0050](../docs/adr/0050-target-architecture.md) folds the Android apps into flavour dimensions (`client`/`embedded` × `play`/`sideload`) and gives desktop and CLI one shared jlink runtime.

## Device workflow

- Use T3 `device_list` and `device_open` only to discover, boot and attach a device to the sidebar for the user to watch, then use the returned device ID for every later operation. Inspect and verify through `agent-device`, not T3 device screenshots.
- For regular device use and exploratory debugging, use the `agent-device` CLI returned by `device_open`, keeping its exact executable path and all target, config and session flags. Read its installed help, prefer current element refs/selectors, and use its screenshots when visual evidence is needed. Verify the requested result in the UI; routine interaction needs no regression run.
- For repeatable verification after code changes, run the Compose UI flows first: `./gradlew :client:ui:jvmTest --tests 'kinuvo.ui.e2e.*'` (screenshots in `client/ui/build/screens/flows/`). They run the whole app against the real in-process Server.
- For device-level behaviour, read [.maestro/README.md](../.maestro/README.md). Mockstro is WireMock-based, so `mockstrow` regression runs are paused until it is adapted. Run the flows in `.maestro/flows/mobile/` with plain Maestro against the fixture launcher (`./scripts/gradle-run.sh :testing:fixture-server:run chat`, which prints its URL and pairing code). Open the designated device through T3 first so the user can watch, and use only a device designated for this checkout. If T3 is unavailable, report that.
- Finish interactive automation before running Maestro on a device: while a Maestro run owns a device, leave it to Maestro (no `agent-device`, Maestro MCP or manual ADB UI commands). The T3 sidebar's video stream is passive, never a controller.
- Maestro MCP is for explicitly requested Maestro investigation or flow authoring. If a required tool is unavailable, report that and use an available alternative, keeping the test setup as it was.
- Use ADB on Android and `xcrun simctl`/`devicectl` on Apple platforms for logs, shell commands, port forwarding and diagnostics the interactive driver doesn't cover. Always target an explicit serial or UDID; drive UI through element refs, with raw coordinates only as a last resort.
- New regression coverage goes in `client/ui/test@jvm/e2e/` and `testing/server-testing`. Extend `.maestro/flows/mobile/` only for device-level behaviour (native pickers, permissions, voice, OS lifecycle, real network). Use a real Server only when the task requires that integration. Keep the checkout's home and device assignments separate from other branches.
