// An executable jar with nested dependency jars (Spring Boot loader layout), pruned by the CLI packaging task.
plugins {
    id("org.springframework.boot")
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "${project.name}-jvm-executable.jar"
    // A dropped jar only shows up when the Server fails to start.
    duplicatesStrategy = DuplicatesStrategy.FAIL
    // Skiko, QuickJS and Rive load native libraries.
    manifest.attributes("Enable-Native-Access" to "ALL-UNNAMED")
}
tasks.named<Jar>("jar") { enabled = false }
