import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform

plugins {
    id("kinuvo.desktop-app")
}

nucleus.application {
    mainClass = "kinuvo.desktop.MainKt"
    // Skiko, QuickJS and Rive load native libraries; macOS needs AppKit on the first thread.
    jvmArgs += "--enable-native-access=ALL-UNNAMED"
    if (DefaultNativePlatform.getCurrentOperatingSystem().isMacOsX) jvmArgs += "-XstartOnFirstThread"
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
