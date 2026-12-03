plugins {
    id("kinuvo.kmp-lib")
    id("kinuvo.compose")
}

kinuvo { jvm(); android(); ios(); web() }

compose.resources {
    packageOfResClass = "ui.generated.resources"
    customDirectory("commonMain", provider { layout.projectDirectory.dir("composeResources") })
}

dependencies {
    "commonMainImplementation"(libs.compose.components.resources)
    "commonMainApi"(projects.client.app)
    "commonMainApi"(libs.compose.foundation)
    "commonMainApi"(libs.composables.ui)
    "commonMainApi"(libs.icons.lucide.cmp)
    "commonMainImplementation"(libs.composeunstyled.tooltip)
    "commonMainImplementation"(libs.compose.interaction.capabilities)
    "commonMainImplementation"(libs.ripple.indication)
    "commonMainImplementation"(libs.multiplatform.markdown.renderer)
    "commonMainImplementation"(libs.haze)
    "commonMainImplementation"(libs.haze.blur)
    "commonMainImplementation"(libs.navigation3.ui)
    "commonMainApi"(libs.lifecycle.viewmodel.compose)
    "commonMainImplementation"(libs.lifecycle.viewmodel.navigation3)
    "commonMainImplementation"(libs.koin.compose.viewmodel)
    "commonMainImplementation"(libs.kotlinx.datetime)
    "commonMainImplementation"(libs.qrose)
    "commonMainImplementation"(libs.a2ui.compose)
    "jvmAndAndroidMainImplementation"(libs.rive.cmp)
    "androidMainImplementation"(libs.rive.android)
    "jvmAndMobileMainImplementation"(projects.libs.diagnostics)
    "webMainImplementation"(libs.kotlinx.browser)
    "jvmMainImplementation"(libs.nucleus.share)
    "jvmMainImplementation"(libs.nucleus.webview)
    "jvmMainImplementation"(libs.nucleus.window.runtime)
    "jvmMainImplementation"(libs.filekit.dialogs)
    "jvmMainImplementation"(libs.webrtc.java)
    "jvmMainImplementation"(variantOf(libs.webrtc.java) { classifier("macos-aarch64") })
    "jvmMainImplementation"(variantOf(libs.webrtc.java) { classifier("macos-x86_64") })
    "jvmMainImplementation"(variantOf(libs.webrtc.java) { classifier("windows-x86_64") })
    "jvmMainImplementation"(variantOf(libs.webrtc.java) { classifier("linux-x86_64") })
    "androidMainImplementation"(libs.webkit)
    "androidMainApi"(libs.koin.android)
    "androidMainImplementation"(libs.activity.compose)
    "androidMainImplementation"(libs.browser)
    "androidMainImplementation"(libs.play.services.code.scanner)
    "androidMainImplementation"(libs.firebase.messaging)
    "androidMainImplementation"(libs.stream.webrtc.android)
    "commonTestImplementation"(libs.compose.ui.test)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
    "jvmTestImplementation"(libs.kotlinx.coroutines.swing)
    "jvmTestImplementation"(projects.testing.harnessTesting)
    "jvmTestImplementation"(composeDesktopRuntime(libs.versions.compose.asProvider().get()))
    "jvmTestImplementation"(projects.testing.serverTesting)
}
