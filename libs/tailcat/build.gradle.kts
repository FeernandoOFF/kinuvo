// Native Tailcat binding over TailPocket (FFM on the JVM, JNI on Android, a Swift-installed entry point on iOS): adapter for the Server and client Tailcat ports. Only app shells depend on it.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainImplementation"(projects.protocol)
    "commonMainImplementation"(projects.client.sdk)
    "commonMainImplementation"(projects.server.pluginApi)
    "commonMainImplementation"(libs.kotlinx.serialization.json)
    "commonMainImplementation"(libs.stately.concurrent.collections)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
    "jvmTestImplementation"(projects.testing.serverTesting)
}
