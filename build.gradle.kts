plugins { id("kinuvo.native-speech") }

// JVM tests of the modules a CI suite does not name, so `./gradlew jvmTestRest` covers the remaining modules.
val namedSuites = setOf(":client:ui", ":server:jvm", ":server:embedded", ":server:core", ":plugins:browser", ":apps:cli")

val jvmTestRest = tasks.register("jvmTestRest") {
    group = "verification"
    description = "Runs the JVM tests of every module not in a named CI suite"
}

subprojects {
    if (path in namedSuites) return@subprojects
    plugins.withId("org.jetbrains.kotlin.multiplatform") { jvmTestRest { dependsOn(tasks.matching { it.name == "jvmTest" }) } }
    plugins.withId("org.jetbrains.kotlin.jvm") { jvmTestRest { dependsOn(tasks.named("test")) } }
}
