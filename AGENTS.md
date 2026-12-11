# Kinuvo

Self-hosted personal AI assistant. Terms: `CONTEXT.md`. Architecture: [ADR 0050](docs/adr/0050-target-architecture.md) is the target every change moves towards; active decisions are in `docs/adr/`, earlier ones in `docs/adr/archive/`.

## Layout

Each area has its own `AGENTS.md` with its rules and test commands; read it before changing code there.

- `protocol/`: wire and domain values (KMP, incl. web).
- `client/`: `sdk` (transport), `app` (feature logic), `ui` (Compose Multiplatform). No dependency on Server, harness, plugin or provider modules.
- `harness/`: runs Agents, no Server dependencies: `api`, `builtin`, `acp`, `remote`.
- `gateways/`: other ways into a Server: `acp-agent`, `kinuvo-mcp`.
- `server/`: `plugin-api`, `core`, `rpc`, and the `jvm` and `embedded` hosts.
- `plugins/` and `providers/`: Server plugins and model providers.
- `testing/`: scripted models, the in-process `TestServer`, the harness contract suite, module layering checks, the Maestro fixture launcher.
- `apps/`: platform shells and the `kinuvo` CLI. Device and simulator work: `apps/AGENTS.md`.

## Build

Gradle (Kotlin DSL, convention plugins in `build-logic/`, versions in `gradle/libs.versions.toml`): `./gradlew :<module path>:compileKotlinJvm`, `./gradlew :<module path>:jvmTest` (`:test` for JVM-only modules). Build and test only the modules you touched; an unscoped `./gradlew build` is never needed. Releases: [docs/releasing.md](docs/releasing.md).

Tests use TestBalloon; kotlin-test supplies assertions only. Select a suite with `--tests 'kinuvo.ui.e2e.SessionFlowTest*'` or a test with `--tests ';package.Suite;readable test name'`. Live suites report skipped unless their environment gate is enabled. `./gradlew :client:ui:screenshotGallery` renders optional PNGs to `client/ui/build/screens/`; galleries are excluded from normal tests and `check`. See [local testing](docs/local-testing.md#tests-and-screenshot-gallery).

## Commits

- Every commit follows [Conventional Commits](https://www.conventionalcommits.org): `type(scope): subject`. CI rejects pull requests with other commit subjects (merges excepted).
- Types: `feat`, `fix`, `perf`, `refactor`, `style`, `test`, `docs`, `build`, `ci`, `chore`, `revert`. Append `!` for breaking protocol or config changes.
- Scope is the feature or area, lowercase, matching `client/app` feature names where one fits: `agents`, `sessions`, `chat`, `voice`, `browser`, `screens`, `computers`, `surfaces`, `notifications`, `models`, `approvals`, `onboarding`, `settings`, `ui`, `server`, `core`, `harness`, `plugins`, `ios`, `android`, `desktop`, `cli`, `release`. Omit it for repo-wide changes.
- Subject: imperative, lowercase start, no trailing period, at most 72 characters. Explain why in the body when it isn't obvious.
- One logical change per commit, each with a final subject; squash work-in-progress, fixup and round-numbered commits before main.

## Preferences

- Use the `CONTEXT.md` terms in code and docs.
- Document current behaviour and decisions, with future work clearly identified. Leave POC narratives, abandoned implementations, stash references and development-session history out.
- Use imports for type names; fully qualified names only where names conflict.
- Write minimal code with few comments, and match the surrounding style.
- Keep tests deterministic: injected clock and dispatchers, virtual time, and waits on events or state.

### Docs

- Write `docs/` user guides in plain language for owners, about what they can do, not how it is implemented.
- Record decisions in `docs/adr/`: short, one file per decision, the next free number after the highest active ADR, frontmatter `title` and `description`.
- Put contributor how-tos under the Contributing sidebar group or in module READMEs, and area rules in that area's `AGENTS.md`.
- Keep plan, handoff and session documents out of the repository.

### Agent files

Each `AGENTS.md` has a `CLAUDE.md` next to it containing only `@AGENTS.md`, so every harness loads the same rules. Add the pair together when a new area needs its own rules.

## Isolated local testing

- Read [docs/local-testing.md](docs/local-testing.md) before running a local Server or app. If present, `docs/local-testing.local.md` records this machine's assignments.
- Use `mise run desktop:personal` for the personal home and `mise run desktop:test` for disposable testing. Defaults are `~/.kinuvo` (8787) and `~/.kinuvo-test` (8791); override with `KINUVO_PERSONAL_HOME`/`KINUVO_PERSONAL_PORT` or `KINUVO_TEST_HOME`/`KINUVO_TEST_PORT`. Copy data between homes only when the user asks.
- Other tasks inherit `KINUVO_HOME` and `KINUVO_EMBEDDED_PORT` normally; no checkout initialization or pins are required. Use scoped `mise run gradle -- ...` commands and `mise run exec -- ...` for scripts. Leave the OS `HOME` unchanged.
- The Gradle wrapper (`./gradlew`) is the only build entry point. Packaging and Mockstro inherit the caller's environment without loading checkout pins.
- Before starting a Server, stop any Server using the same home. The macOS launch service has one label across homes; manage it only from its assigned checkout.
- Fix shared bugs on main, then bring main into experimental branches. Keep experimental data and app identities separate.
