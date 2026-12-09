plugins {
    id("kinuvo.kmp-lib")
    id("kinuvo.compose")
}

kinuvo { jvm(); android(); ios(); web() }

compose.resources {
    packageOfResClass = "ui.generated.resources"
    customDirectory("commonMain", provider { layout.projectDirectory.dir("composeResources") })
}

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(libs.compose.components.resources)
                api(projects.client.app)
                api(libs.compose.foundation)
                api(libs.composables.ui)
                api(libs.icons.lucide.cmp)
                implementation(libs.composeunstyled.tooltip)
                implementation(libs.compose.interaction.capabilities)
                implementation(libs.ripple.indication)
                implementation(libs.multiplatform.markdown.renderer)
                implementation(libs.haze)
                implementation(libs.haze.blur)
                implementation(libs.navigation3.ui)
                api(libs.lifecycle.viewmodel.compose)
                implementation(libs.lifecycle.viewmodel.navigation3)
                implementation(libs.koin.compose.viewmodel)
                implementation(libs.kotlinx.datetime)
                implementation(libs.qrose)
                implementation(libs.a2ui.compose)
            }
        }
        getByName("jvmAndAndroidMain").dependencies {
            implementation(libs.rive.cmp)
        }
        getByName("androidMain").dependencies {
            implementation(libs.rive.android)
            implementation(libs.webkit)
            api(libs.koin.android)
            implementation(libs.activity.compose)
            implementation(libs.browser)
            implementation(libs.play.services.code.scanner)
            implementation(libs.firebase.messaging)
            implementation(libs.stream.webrtc.android)
        }
        getByName("jvmAndMobileMain").dependencies {
            implementation(projects.libs.diagnostics)
        }
        getByName("webMain").dependencies {
            implementation(libs.kotlinx.browser)
        }
        jvmMain {
            dependencies {
                implementation(libs.nucleus.share)
                implementation(libs.nucleus.webview)
                implementation(libs.nucleus.window.runtime)
                implementation(libs.filekit.dialogs)
                implementation(libs.webrtc.java)
                implementation(project.dependencies.variantOf(libs.webrtc.java) { classifier("macos-aarch64") })
                implementation(project.dependencies.variantOf(libs.webrtc.java) { classifier("macos-x86_64") })
                implementation(project.dependencies.variantOf(libs.webrtc.java) { classifier("windows-x86_64") })
                implementation(project.dependencies.variantOf(libs.webrtc.java) { classifier("linux-x86_64") })
            }
        }
        commonTest {
            dependencies {
                implementation(libs.compose.ui.test)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        jvmTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.swing)
                implementation(projects.testing.harnessTesting)
                implementation(composeDesktopRuntime(libs.versions.compose.asProvider().get()))
                implementation(projects.testing.serverTesting)
            }
        }
    }
}

val jvmTests = tasks.named<Test>("jvmTest") {
    filter.excludeTestsMatching("*Gallery*")
}

tasks.register<Test>("screenshotGallery") {
    group = "verification"
    description = "Renders the optional screenshot gallery into build/screens"
    testClassesDirs = jvmTests.get().testClassesDirs
    classpath = jvmTests.get().classpath
    filter.includeTestsMatching("*Gallery*")
    outputs.dir(layout.buildDirectory.dir("screens"))
}
