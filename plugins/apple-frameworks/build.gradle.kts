// Apple Reminders and Calendar (EventKit) as a Task provider and Agent tools on macOS and iPhone Servers; the Swift core is in native/.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.server.pluginApi)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
