plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.server.core)
                implementation(projects.gateways.http)
                implementation(projects.client.sdk)
                implementation(projects.server.rpc)
                api(projects.harness.builtin)
                implementation(projects.harness.remote)
                implementation(projects.server.remote)
                implementation(projects.providers.codex)
                implementation(projects.providers.koog)
                implementation(projects.plugins.mcp)
                implementation(projects.plugins.firecrawl)
                implementation(projects.plugins.ntfy)
                implementation(projects.plugins.todoist)
                implementation(projects.plugins.caldav)
                implementation(projects.plugins.executor)
                implementation(projects.plugins.anytype)
            }
        }
        getByName("androidMain").dependencies {
            implementation(projects.providers.litert)
            implementation(projects.plugins.browser)
            implementation(libs.webkit)
        }
        jvmTest {
            dependencies { implementation(libs.ktor.client.cio) }
        }
        commonTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
                implementation(projects.client.sdk)
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.turbine)
            }
        }
    }
}
