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

dependencies {
    "commonMainImplementation"(projects.client.ui)
    "commonMainImplementation"(projects.libs.tailcat)
    "commonMainImplementation"(projects.server.embedded)
    "commonMainApi"(projects.plugins.appleFrameworks)
    "commonMainApi"(projects.providers.apple)
}
