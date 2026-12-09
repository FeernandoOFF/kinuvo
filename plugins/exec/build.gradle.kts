// Exec backends (host, container, ssh) and the shell/file tools.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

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
        jvmTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
            }
        }
    }
}
