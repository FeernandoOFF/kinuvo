plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { android() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.client.app)
                implementation(libs.koin.android)
            }
        }
    }
}
