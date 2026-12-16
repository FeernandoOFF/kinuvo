plugins { id("kinuvo.kmp-lib") }

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.server.pluginApi)
                implementation(projects.client.sdk)
            }
        }
    }
}
