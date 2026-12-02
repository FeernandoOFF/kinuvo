plugins {
    id("kinuvo.desktop-app")
}

nucleus.application {
    mainClass = "kinuvo.desktop.MainKt"
}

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
