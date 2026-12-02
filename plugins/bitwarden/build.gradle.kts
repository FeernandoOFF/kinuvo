// Bitwarden Secrets Manager for Secret references (`${bws://…}`), through the bws CLI and a machine account access token.
plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    api(projects.server.pluginApi)
    testImplementation(projects.testing.harnessTesting)
    testImplementation(libs.kotlinx.coroutines.test)
}
