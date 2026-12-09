import org.gradle.jvm.toolchain.JvmVendorSpec

// The desktop app: Compose, Compose Hot Reload and the Nucleus plugin (run, hot reload, packaging).
plugins {
    id("kinuvo.jvm-lib")
    id("kinuvo.compose")
    id("org.jetbrains.compose.hot-reload")
    id("dev.nucleusframework")
}

// Set -Pkinuvo.jbr=true to require a JetBrains Runtime (hot reload and packaging want one; any JDK 25 compiles).
if (providers.gradleProperty("kinuvo.jbr").orNull == "true") {
    kotlin {
        jvmToolchain {
            languageVersion = JavaLanguageVersion.of(25)
            vendor = JvmVendorSpec.JETBRAINS
        }
    }
}

val versionResource = tasks.register<VersionResource>("versionResource") {
    releaseVersion.set(providers.gradleProperty("kinuvoVersion").map { it.removePrefix("v") }.orElse(""))
    resourceDirectory.set(layout.buildDirectory.dir("generated/version"))
}
sourceSets.main { resources.srcDir(versionResource.flatMap { it.resourceDirectory }) }

if (hostOs == "macos") {
    for ((producer, type) in mapOf("createDistributable" to "main", "createReleaseDistributable" to "release")) {
        val patch = tasks.register<PatchLaunchAgent>("patch${producer.replaceFirstChar { it.uppercase() }}LaunchAgent") {
            dependsOn(producer)
            appBundle.set(layout.buildDirectory.dir("compose/binaries/$type/app/Kinuvo.app"))
            patchScript.set(rootProject.layout.projectDirectory.file("scripts/patch-launch-agent.sh"))
            signingIdentity.set(providers.environmentVariable("KINUVO_MACOS_SIGN_IDENTITY").orElse("-"))
            keychain.set(providers.environmentVariable("KINUVO_MACOS_KEYCHAIN"))
        }
        tasks.matching { it.name == producer }.configureEach { finalizedBy(patch) }
        // Finalizers run before dependants, including Nucleus's installer and notarization tasks.
    }
}
