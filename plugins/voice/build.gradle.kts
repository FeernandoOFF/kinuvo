// Speech models downloaded to the Server and run by a native worker, offered as the Server's voice.
plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    api(projects.server.pluginApi)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(projects.testing.harnessTesting)
}
