plugins {
    id("kinuvo.kmp-lib")
    id("kinuvo.compose")
}

// The Xcode project's "Build Kotlin" phase runs :apps:ios:embedAndSignAppleFrameworkForXcode and imports `KotlinModules`.
kinuvo {
    iosApp("KotlinModules") {
        export(projects.plugins.appleFrameworks)
        export(projects.providers.apple)
    }
}

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(projects.client.ui)
                implementation(projects.libs.tailcat)
                implementation(projects.server.embedded)
                api(projects.plugins.appleFrameworks)
                api(projects.providers.apple)
            }
        }
    }
}
