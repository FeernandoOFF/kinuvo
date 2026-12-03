import dev.nucleusframework.desktop.application.dsl.TargetFormat
import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform

plugins {
    id("kinuvo.desktop-app")
    id("kinuvo.boot-jar")
}

nucleus.application {
    mainClass = "kinuvo.desktop.MainKt"
    // Skiko, QuickJS and Rive load native libraries; macOS needs AppKit on the first thread.
    jvmArgs += "--enable-native-access=ALL-UNNAMED"
    if (DefaultNativePlatform.getCurrentOperatingSystem().isMacOsX) jvmArgs += "-XstartOnFirstThread"

    nativeDistributions {
        packageName = "Kinuvo"
        // The release version without a leading v; local builds are 0.1.0.
        packageVersion = providers.gradleProperty("kinuvoVersion").getOrElse("0.1.0")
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
        targetFormats(TargetFormat.Dmg, TargetFormat.Deb, TargetFormat.Zip)

        macOS {
            bundleID = "dev.kinuvo.desktop"
            iconFile.set(file("icons/Kinuvo.icns"))
            entitlementsFile.set(file("entitlements.plist"))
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
        }
    }
}

// Run from the checkout root so KINUVO_HOME, libs/*/prebuilt and build/ resolve as they always have.
tasks.withType<JavaExec>().configureEach { workingDir = rootDir }

dependencies {
    implementation(projects.client.ui)
    implementation(projects.server.jvm)
    implementation(projects.libs.diagnostics)
    implementation(projects.libs.tailcat)
    implementation(projects.plugins.cua)
    implementation(libs.composenativetray)
    implementation(compose.desktop.currentOs)
    implementation(libs.nucleus.nucleus.application)
    implementation(libs.nucleus.decorated.window.tao)
    testImplementation(projects.testing.serverTesting)
    testImplementation(projects.providers.codex)
    testImplementation(libs.webrtc.java)
    testImplementation(libs.kotlinx.coroutines.test)
}
