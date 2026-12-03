// The Server's own screen as a Computer, through cua-driver (https://github.com/trycua/cua) over MCP.
plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    api(projects.server.pluginApi)
    implementation(libs.kotlin.sdk.client)
    testImplementation(libs.kotlinx.coroutines.test)
}
