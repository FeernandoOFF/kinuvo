---
title: "Gradle instead of the Kotlin Toolchain"
description: "Build with Gradle (Kotlin DSL, convention plugins, a version catalog) so Gradle plugins, including Nucleus, are available."
---

Status: Accepted (spike; supersedes [0001](0001-kotlin-toolchain-over-gradle.md))

## Context

ADR 0001 chose the Kotlin Toolchain (Amper, alpha) mainly for Compose Hot Reload on desktop. Compose Hot Reload now ships as a Gradle plugin (`org.jetbrains.compose.hot-reload`) with the same run, reload and MCP surface, so that reason is gone. Meanwhile the project needs what only Gradle plugins offer: the Nucleus plugin (`dev.nucleusframework`) for desktop packaging, auto-update and startup optimizations, Android signing and packaging options (`extractNativeLibs`), a Spring Boot executable jar, and a maintained IDE and CI ecosystem. Amper's module descriptors could not express several of these, and parts of the release pipeline worked around it (a patched APK, restoring jars it overwrote).

## Decision

The whole build is Gradle with the Kotlin DSL:

- `settings.gradle.kts` includes the 47 modules; type-safe project accessors (`projects.server.core`).
- `gradle/libs.versions.toml` holds every version, including the Gradle plugins.
- `build-logic/` holds the convention plugins: `kinuvo.kmp-lib` (platforms through `kinuvo { jvm(); android(); ios(); web() }`), `kinuvo.jvm-lib`, `kinuvo.compose`, `kinuvo.android-app`, `kinuvo.desktop-app` (Compose, Hot Reload, Nucleus) and `kinuvo.boot-jar`. Module build files only declare dependencies.
- The Amper source layout (`src`, `src@jvm`, `test`, `test@jvm`, …) is kept; the convention plugin maps it onto Kotlin source sets and fails the build if a `src@…` directory has no source set. The Amper aliases (`jvmAndAndroid`, `jvmAndMobile`, `iosAndWeb`) are intermediate source sets of the same names.
- Android libraries use `com.android.kotlin.multiplatform.library`; apps use `com.android.application` (AGP 9, built-in Kotlin).
- Compose Hot Reload runs with `:apps:desktop:hotRun`; the MCP server with `:apps:desktop:hotMcpServer`.
- The executable jar `:apps:cli:bootJar` keeps the Spring Boot loader layout used by the Server jar and CLI native pruning. The desktop app is packaged by the Nucleus plugin from its classpath instead.
- The iOS Xcode project's "Build Kotlin" phase runs `:apps:ios:embedAndSignAppleFrameworkForXcode`.

## Consequences

- Gradle plugins are available, and Android release builds no longer need patching.
- Builds are slower to configure than Amper and the Gradle daemon is memory-hungry; the repo limits workers in `gradle.properties` and CI overrides them. Build one module at a time; a bare `./gradlew build` builds every platform.
- The IDE imports a Gradle project (IntelliJ and Android Studio support it natively); Amper's IDE plugin is no longer needed.
- The desktop app is packaged by the Nucleus plugin (`:apps:desktop:packageDistributionForCurrentOS`, `notarizeDistributionForCurrentOS` on macOS) with the voice worker, Swift libraries and Tailcat staged through `appResourcesRootDir`; `:apps:cli:packageJar` and `:apps:cli:packageCli` build the portable jar and CLI archives. Signing, notarization and the voice worker's separate entitlements are unverified outside CI. See [desktop packaging](../contributing/desktop-packaging.md).
- Compose, Kotlin and Nucleus keep their versions (Compose 1.12.1, Kotlin 2.4.20, Nucleus 3.0.0-dev-202611161221, matching Gradle plugin).
