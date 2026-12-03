import dev.nucleusframework.desktop.application.dsl.TargetFormat
import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform

plugins {
    id("kinuvo.desktop-app")
}

val os = DefaultNativePlatform.getCurrentOperatingSystem()
val kinuvoVersion = providers.gradleProperty("kinuvoVersion")
// The release version without a leading v; local builds are 1.0.0.
val release = kinuvoVersion.map { it.removePrefix("v") }.getOrElse("1.0.0")
val resourcesDir = layout.buildDirectory.dir("desktop-resources")

nucleus.application {
    mainClass = "kinuvo.desktop.MainKt"
    // Skiko, QuickJS and Rive load native libraries; macOS needs AppKit on the first thread.
    jvmArgs += "--enable-native-access=ALL-UNNAMED"
    if (os.isMacOsX) jvmArgs += "-XstartOnFirstThread"

    nativeDistributions {
        packageName = "Kinuvo"
        packageVersion = release
        artifactName = "Kinuvo-desktop-$hostPlatform.\${ext}"
        appResourcesRootDir.set(resourcesDir)
        vendor = "Kinuvo"
        description = "Kinuvo, a self-hosted personal assistant"
        homepage = "https://github.com/FeernandoOFF/kinuvo"
        // From jdeps --print-module-deps, plus service-loaded jdk.zipfs and jdk.charsets.
        modules(
            "java.base", "java.desktop", "java.instrument", "java.logging", "java.management", "jdk.management", "java.naming",
            "java.net.http", "jdk.httpserver", "jdk.unsupported", "jdk.zipfs", "jdk.charsets", "jdk.localedata", "jdk.accessibility",
        )
        stripJreFonts = false
        cleanupNativeLibs = true
        protocol("Kinuvo", "kinuvo")
        // The updater replaces a macOS app from the ZIP (the DMG is the first install); Windows updates in place from a per-user NSIS installer.
        targetFormats(
            *when {
                os.isMacOsX -> arrayOf(TargetFormat.Dmg, TargetFormat.Zip)
                os.isLinux -> arrayOf(TargetFormat.Deb, TargetFormat.AppImage)
                else -> arrayOf(TargetFormat.Nsis)
            },
        )

        macOS {
            // jpackage rejects a macOS version that starts with 0, so 0.x releases are 1.x here. The updater compares this
            // version in the bundle and in latest-mac.yml, so both agree; the release tag keeps its own number.
            packageVersion = if (release.startsWith("0.")) "1." + release.removePrefix("0.") else release
            bundleID = "dev.kinuvo.desktop"
            iconFile.set(file("icons/Kinuvo.icns"))
            entitlementsFile.set(file("entitlements.plist"))
            runtimeEntitlementsFile.set(file("entitlements.plist"))
            // `kinuvo service install` registers this agent with SMAppService; it runs `Kinuvo --serve` under the app's identity.
            launchAgents {
                agent("dev.kinuvo.server") {
                    bundleProgram("Contents/MacOS/Kinuvo")
                    arguments("--serve")
                    runAtLoad()
                    keepAlive()
                }
            }
            infoPlist {
                extraKeysRawXml = """
                    <key>NSSpeechRecognitionUsageDescription</key><string>Kinuvo turns speech into messages for your Agent. Apple may process audio when on-device recognition is unavailable.</string>
                    <key>NSRemindersFullAccessUsageDescription</key><string>Enabled Agents can read and change your reminders for you.</string>
                    <key>NSCalendarsFullAccessUsageDescription</key><string>Enabled Agents can read and change your calendar events for you.</string>
                    <key>NSMicrophoneUsageDescription</key><string>Kinuvo listens while Voice chat or Dictation is active.</string>
                """.trimIndent()
            }
            // The same environment variables scripts/package.sh reads; release.yml exports them from a temporary Keychain.
            val identity = providers.environmentVariable("KINUVO_MACOS_SIGN_IDENTITY")
            dmg { sign = identity.isPresent }
            signing {
                sign.set(identity.isPresent)
                this.identity.set(identity)
                keychain.set(providers.environmentVariable("KINUVO_MACOS_KEYCHAIN"))
            }
            notarization {
                keychainProfile.set(providers.environmentVariable("KINUVO_MACOS_NOTARY_PROFILE"))
                keychainPath.set(providers.environmentVariable("KINUVO_MACOS_KEYCHAIN"))
            }
        }
        linux {
            iconFile.set(file("icons/Kinuvo.png"))
            packageName = "kinuvo-desktop"
            shortcut = true
        }
        windows {
            iconFile.set(file("icons/Kinuvo.ico"))
            nsis {
                perMachine = false
                oneClick = true
            }
        }
    }
}

// The voice worker, Tailcat and the Swift natives, built with the host toolchain.
val stageResources = tasks.register<Exec>("stageResources") {
    val directory = resourcesDir.get().asFile
    commandLine(rootProject.file("scripts/stage-desktop-resources.sh"), directory)
    inputs.files(rootProject.fileTree("scripts") { include("stage-desktop-resources.sh", "build-*") })
    inputs.files(fileTree("voice"), fileTree("speech"), fileTree("service"), rootProject.fileTree("libs/tailcat/prebuilt"))
    outputs.dir(directory)
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(stageResources) }

// launchd keys beyond the launchAgents DSL: AssociatedBundleIdentifiers, EnvironmentVariables and ThrottleInterval.
if (os.isMacOsX) {
    val patchScript = rootProject.file("scripts/patch-launch-agent.sh").path
    val binaries = layout.buildDirectory.dir("compose/binaries").get().asFile
    for ((task, type) in mapOf("createDistributable" to "main", "createReleaseDistributable" to "release")) {
        tasks.matching { it.name == task }.configureEach {
            doLast { ProcessBuilder(patchScript, "$binaries/$type/app/Kinuvo.app").inheritIO().start().waitFor().also { check(it == 0) { "patch-launch-agent.sh failed" } } }
        }
    }
}

// The on-device model engine downloads its JNI library on first use, so the jar's 380 MB of platform JNI stays out of the app.
val litertJar = configurations.detachedConfiguration(dependencies.create(libs.litertlm.jvm.get())).apply { isTransitive = false }.singleFile
val litertWithoutJni = tasks.register<Zip>("litertWithoutJni") {
    archiveFileName = "litertlm-jvm-on-demand.jar"
    destinationDirectory = layout.buildDirectory.dir("on-demand")
    from(zipTree(litertJar)) { exclude("com/google/ai/edge/litertlm/jni/**") }
}
configurations.runtimeClasspath { exclude(group = "com.google.ai.edge.litertlm", module = "litertlm-jvm") }

// The release version, read at run time as the /kinuvo-version resource.
val versionResource = tasks.register("versionResource") {
    val file = layout.buildDirectory.file("generated/version/kinuvo-version")
    val text = kinuvoVersion.map { it.removePrefix("v") }
    inputs.property("version", text.orElse(""))
    outputs.file(file)
    doLast { file.get().asFile.apply { parentFile.mkdirs(); if (text.isPresent) writeText(text.get()) else delete() } }
}
sourceSets.main { resources.srcDir(versionResource.map { it.outputs.files.singleFile.parentFile }) }

// Run from the checkout root so KINUVO_HOME, libs/*/prebuilt and build/ resolve as they always have.
tasks.withType<JavaExec>().configureEach { workingDir = rootDir }

dependencies {
    implementation(projects.client.ui)
    implementation(projects.server.jvm)
    implementation(projects.libs.diagnostics)
    implementation(projects.libs.tailcat)
    implementation(projects.plugins.cua)
    implementation(libs.nucleus.tray)
    implementation(libs.nucleus.updater.runtime)
    implementation(composeDesktopRuntime(libs.versions.compose.asProvider().get()))
    implementation(libs.nucleus.nucleus.application)
    runtimeOnly(files(litertWithoutJni))
    runtimeOnly(libs.gson)
    runtimeOnly(libs.kotlin.reflect)
    testImplementation(projects.testing.serverTesting)
    testImplementation(libs.nucleus.updater.testing)
    testImplementation(projects.providers.codex)
    testImplementation(libs.webrtc.java)
    testImplementation(libs.kotlinx.coroutines.test)
}
