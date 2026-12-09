// 1Password as a password manager for Secret references (`${op://…}`), through the op CLI and a service account token.
plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    api(projects.server.pluginApi)
    testImplementation(projects.testing.harnessTesting)
    testImplementation(libs.kotlinx.coroutines.test)
}
