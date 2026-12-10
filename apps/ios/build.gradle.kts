plugins {
    id("kinuvo.kmp-lib")
    id("kinuvo.compose")
}

// The Xcode project's "Build Kotlin" phase runs :apps:ios:embedAndSignAppleFrameworkForXcode and imports `KotlinModules`.
kinuvo {
    // Every module whose declarations the Swift sources call (NativeApp, BoardViewModel, AgentInfo, TailcatIosKt…).
    iosApp("KotlinModules") {
        export(projects.client.ui)
        export(projects.client.app)
        export(projects.protocol)
        export(projects.libs.tailcat)
        export(projects.plugins.appleFrameworks)
        export(projects.providers.apple)
    }
}

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.client.ui)
                api(projects.client.app)
                api(projects.protocol)
                api(projects.libs.tailcat)
                implementation(projects.server.embedded)
                implementation(projects.plugins.browser)
                api(projects.plugins.appleFrameworks)
                api(projects.providers.apple)
            }
        }
    }
}
