plugins {
    id("kinuvo.kmp-lib")
    id("kinuvo.compose")
}

kinuvo { wasmJsApp() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(projects.client.ui)
            }
        }
    }
}
