// Proton Pass as a password manager for Secret references (`${pass://…}`), through pass-cli and an AI agent access token.
plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    api(projects.server.pluginApi)
    testImplementation(projects.testing.harnessTesting)
    testImplementation(libs.kotlinx.coroutines.test)
}
