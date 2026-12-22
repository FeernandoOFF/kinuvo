pluginManagement {
    includeBuild("build-logic")
    repositories {
        // Google's Maven Central mirror first: CI hits Central's 429 rate limit without a warm cache.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        // AGP lives on Google's repository; the Portal would forward it to Central and its 429s.
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.PREFER_SETTINGS
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
        // Node.js, Yarn and Binaryen for the Kotlin/Wasm web app; the Kotlin plugin adds these only to project repositories.
        exclusiveContent {
            forRepository {
                ivy("https://nodejs.org/dist") {
                    patternLayout { artifact("v[revision]/[artifact](-v[revision]-[classifier]).[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("org.nodejs", "node") }
        }
        exclusiveContent {
            forRepository {
                ivy("https://github.com/yarnpkg/yarn/releases/download") {
                    patternLayout { artifact("v[revision]/[artifact](-v[revision]).[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("com.yarnpkg", "yarn") }
        }
        exclusiveContent {
            forRepository {
                ivy("https://github.com/WebAssembly/binaryen/releases/download") {
                    patternLayout { artifact("version_[revision]/[artifact]-version_[revision]-[classifier].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("com.github.webassembly", "binaryen") }
        }
    }
}

rootProject.name = "kinuvo"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":apps:android")
include(":apps:android-embedded")
include(":apps:android-play")
include(":apps:cli")
include(":apps:desktop")
include(":apps:ios")
include(":apps:web")
include(":client:app")
include(":client:sdk")
include(":client:ui")
include(":client:ui:android-computer")
include(":gateways:acp-agent")
include(":gateways:http")
include(":gateways:kinuvo-mcp")
include(":harness:acp")
include(":harness:api")
include(":harness:builtin")
include(":harness:claude-code")
include(":harness:codex")
include(":harness:remote")
include(":libs:diagnostics")
include(":libs:sources")
include(":libs:tailcat")
include(":plugins:anytype")
include(":plugins:apple-frameworks")
include(":plugins:bitwarden")
include(":plugins:browser")
include(":plugins:caldav")
include(":plugins:cua")
include(":plugins:exec")
include(":plugins:executor")
include(":plugins:firecrawl")
include(":plugins:mcp")
include(":plugins:ntfy")
include(":plugins:onepassword")
include(":plugins:protonpass")
include(":plugins:todoist")
include(":plugins:voice")
include(":protocol")
include(":protocol:runtime")
include(":providers:apple")
include(":providers:codex")
include(":providers:koog")
include(":providers:litert")
include(":server:core")
include(":server:embedded")
include(":server:jvm")
include(":server:plugin-api")
include(":server:remote")
include(":server:rpc")
include(":server:storage")
include(":testing:fixture-server")
include(":testing:harness-testing")
include(":testing:server-testing")
