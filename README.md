# Kinuvo

A self-hosted personal AI assistant. Talk to named Agents that remember you across conversations, work with your Knowledge (Obsidian, Anytype), run Routines and Tasks, and use MCP servers, Skills and Computers. One Server owns your Agents; your Devices connect to it.

Devices connect to an HTTP(S) base URL. Operations use HTTP requests, and updates and Device calls share an SSE stream. Embedded Servers offer the same operations through an in-process port; see [the transport](client/sdk/README.md) and [architecture](docs/adr/0050-target-architecture.md).

![Kinuvo: pair your Devices, choose where the model, harness and tools run, and approve what the Agent does](docs/assets/demo.gif)

## Install

macOS and Linux:

```sh
curl -fsSL https://raw.githubusercontent.com/FeernandoOFF/kinuvo/main/install.sh | sh
```

Windows PowerShell:

```powershell
irm https://raw.githubusercontent.com/FeernandoOFF/kinuvo/main/install.ps1 | iex
```

[Documentation and getting started](https://kinuvo.feernandooff.com/) · [Download apps](https://github.com/FeernandoOFF/kinuvo/releases/latest)

## Build from source

The optional Tailcat transport uses prebuilt native libraries pinned by
`libs/tailcat/prebuilt.json` and downloaded from GitHub Releases into the
git-ignored `libs/tailcat/prebuilt` (`mise run libs:fetch`, run automatically
by the `mise` tasks); building from source needs no Go or NDK. Only
`libs/tailcat/build.sh` rebuilds them when the native build inputs change. Running
`./gradlew` directly needs a prior `mise run libs:fetch` (or `scripts/libs.sh fetch`).

Built with Gradle (`./gradlew`, no install needed; JDK 25 is provisioned automatically):

```sh
./gradlew :apps:cli:run --args=serve   # the Server
./gradlew :apps:desktop:run            # the desktop app (:apps:desktop:hotRun for Compose Hot Reload)
./gradlew :server:core:jvmTest         # one module's TestBalloon suites
```

Select one suite with `--tests 'kinuvo.protocol.model.ImageModelResolutionTest*'`; see [test filters and screenshot galleries](docs/local-testing.md#tests-and-screenshot-gallery).

Build one module at a time (`:<path>:compileKotlinJvm`, `:<path>:jvmTest`); a bare `./gradlew build` compiles every module for every platform.

In a pinned development checkout, use the mise commands in [local testing](docs/local-testing.md). See [AGENTS.md](AGENTS.md) for layout, [CONTEXT.md](CONTEXT.md) for terms and [releasing](docs/releasing.md) for packaging.

## License

[MIT](LICENSE)
