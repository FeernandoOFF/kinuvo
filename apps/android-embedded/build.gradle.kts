plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { android() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(projects.libs.tailcat)
                implementation(projects.client.app)
                implementation(projects.server.embedded)
                implementation(projects.plugins.exec)
                implementation(projects.harness.acp)
                implementation(libs.koin.android)
            }
        }
    }
}
