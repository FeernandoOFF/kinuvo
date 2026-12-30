---
title: "Local testing"
description: "Choose personal or test data when launching Kinuvo."
---

## Desktop homes

No checkout initialization is required. Choose the desktop home when launching:

```sh
mise run desktop:personal
mise run desktop:test
mise run desktop:test -- --compose-hot-reload
```

`desktop:personal` uses `~/.kinuvo` on port 8787. `desktop:test` uses
`~/.kinuvo-test` on port 8791. Both forward arguments to the same desktop launcher,
including the packaged macOS app needed for Voice chat permissions.

Override each target independently in your shell or ignored `mise.local.toml`:

```sh
KINUVO_PERSONAL_HOME=/absolute/personal-data KINUVO_PERSONAL_PORT=8790 mise run desktop:personal
KINUVO_TEST_HOME=/absolute/test-data KINUVO_TEST_PORT=8791 mise run desktop:test
```

These tasks explicitly select their target even if `KINUVO_HOME` is inherited.
They do not copy or delete data. Homes isolate data and preferences, but not
external services, files, shared credentials, or OS capture/speech permissions.
Stop any Server using the selected home before launching another. Back up data
before opening it with an incompatible version. Separate ports allow the two
homes to run concurrently; never run multiple Servers against one home.

## Other tasks

Other tasks inherit the environment normally. `desktop` defaults to `~/.kinuvo`
and port 8787; `server` uses its normal CLI defaults and accepts `--port`.

```sh
KINUVO_HOME=/absolute/test-data mise run server -- --port 8791
KINUVO_HOME=/absolute/test-data mise run cli -- pair --manage
mise run android -- --device-id <android-serial>
mise run ios -- -p iosSimulatorArm64 --device-id <simulator-udid>
mise run gradle -- :client:app:jvmTest
mise run exec -- <command> <args>
mise run test:tasks
```

Tasks run from the checkout root and forward arguments without requiring home or
port files. The Gradle wrapper (`./gradlew`) is the only build entry point. Packaging and
Mockstro inherit the caller's environment. Historical `.kinuvo-home` and
`.kinuvo-port` files are no longer read; existing data directories are untouched.
Keep machine-specific operating notes in ignored `docs/local-testing.local.md`
and device assignments in ignored `.maestro/mockstro.local.yaml`. Use only devices
designated for this checkout and finish interactive device control before Mockstro;
see [.maestro/README.md](../.maestro/README.md).

## Tests and screenshot gallery

Run one module at a time:

```sh
./gradlew :client:app:jvmTest
./gradlew :client:ui:jvmTest --tests 'kinuvo.ui.e2e.SessionFlowTest*'
./gradlew :protocol:jvmTest --tests ';kinuvo.protocol.model.ImageModelResolutionTest;prefers chat model'
```

Tests use TestBalloon. A suite's Kotlin property names its path; start a filter
with `;` to select a readable test name within that suite. Use `--tests` more than
once to include multiple paths. `-Pkinuvo.test.exclude=path*,other.path*` excludes
suite paths. CI keeps separate server, UI sessions, UI settings, remaining UI,
and remaining module suites. Test counts include disabled tests.

Credentialed and native Live suites are skipped unless their documented
`KINUVO_LIVE_*` or test-resource environment variable is set. Skips appear in the
test report. `KINUVO_LIVE_NATIVE=1` enables the native JVM live-call peer tests.

`KINUVO_LIVE_ACP=1` runs real `claude-agent-acp` and `codex-acp` through a test
Server as plain ACP connections: option discovery, a one-word prompt, cancel and
resume after a restart. Claude Code and Codex are native connections in the
apps; this suite only checks their ACP adapters. Each adapter must be on `PATH`
and signed in (`claude`, `codex login`); a missing one is skipped. It uses your
subscription, so run it by hand only, never in CI:

```sh
KINUVO_LIVE_ACP=1 ./gradlew :testing:server-testing:test --tests 'kinuvo.testing.server.LiveAcpTest*' --rerun
```

`KINUVO_LIVE_CODEX=1` runs the native Codex adapter against the installed `codex`
(0.178 to 0.180, signed in with `codex login`; the login's `auth.json` is linked into a
private home) in temporary directories: the probe, config canaries, shell and patch
allow and deny, hook failures, stop and loss, Kinuvo MCP rotation and resume. It uses
your subscription (about a dozen small turns on `gpt-6-luna`; override with
`KINUVO_LIVE_CODEX_MODEL`), so run it by hand only: `KINUVO_LIVE_CODEX=1 ./gradlew :harness:codex:jvmTest --tests 'kinuvo.harness.codex.CodexLiveTest*'`.

`KINUVO_LIVE_SERVER=1` boots the real Server as a separate process and talks to
it over real HTTP: pairing, a chat round trip, and persistence across a
restart. It also checks that the retired socket endpoint returns 404 without upgrading. No credentials needed (a scripted model); build the process once, then
run the opt-in suite, or use `mise run test:live-server` for both:

```sh
./gradlew :testing:fixture-server:installDist
KINUVO_LIVE_SERVER=1 ./gradlew :testing:server-testing:test --tests 'kinuvo.testing.server.LiveServerTest*' --rerun
```

```sh
./gradlew :client:ui:screenshotGallery
```

The gallery writes PNGs to `client/ui/build/screens`. It is excluded from normal
UI tests, `check`, and CI suites. Behavioral UI tests still write their own
screenshots. Rendering a gallery is a visual aid, not a regression assertion.

Some flow steps call `assertScreenshot` instead, comparing against a golden
committed at `client/ui/test@jvm/screens/<name>.<os>.png` (CI's ubuntu is the
source of truth; macOS and Linux render fonts differently, so goldens are kept
per OS). `-Pkinuvo.screens.record=true` rewrites them instead of comparing; the
`record-screens` GitHub Actions workflow runs that on ubuntu and uploads the
result to commit.

## Standalone services and mobile apps

An installed service runs its installed jar, not the source checkout. Build a new
Server with `./gradlew :apps:cli:packageJar` (`dist/kinuvo.jar`), preserve the previous jar, stop the service,
replace the installed jar, then restart and verify it. Keep its existing home,
port and network configuration. macOS uses one launch-service label across data
homes; only its assigned checkout should manage it.

JVM diagnostics use kotlin-logging through SLF4J and Logback. Interactive commands
and the desktop app log to stderr, leaving CLI results on stdout. `KINUVO_LOG_LEVEL`
sets the minimum level (default `INFO`). The desktop app, `kinuvo serve` and the login
service also write redacted, size-capped files (`desktop.log`, `cli.log`, `service.log`,
four files of about 1 MiB each) to `<home>/logs/` and uncaught crashes to
`<home>/crashes/`; Settings → About → Share logs zips them (see
[Share your logs](support.md#share-your-logs)). Installed services use
`logback-service.xml` and `-Dkinuvo.log.file=<home>/logs/server.log`: the file rolls
daily or at 10 MB, with seven days of compressed archives capped at 100 MB.
Raw process output, including failures before logging starts, goes to
`logs/service-output.log`. `service logs` shows both files and `--follow` follows
their names across rotation. Reinstall existing service definitions after this
logging change so process output and the rolling file have separate paths.

Mobile apps use their own application containers. To keep two versions installed
with independent app data, use separate application IDs or separate devices.
Separate Server homes alone do not isolate mobile app installations. On iOS, the
background task identifier follows the app's bundle identifier. If builds register
the same URL scheme, enter pairing details manually to avoid opening the wrong app.
Use the Mac's reachable LAN or private HTTPS address when pairing a physical phone;
localhost on the phone refers to the phone itself.
