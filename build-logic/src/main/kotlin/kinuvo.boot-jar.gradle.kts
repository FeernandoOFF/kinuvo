// An executable jar with nested dependency jars (Spring Boot loader layout), which scripts/package-natives.py prunes.
plugins {
    id("org.springframework.boot")
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "${project.name}-jvm-executable.jar"
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    // Skiko, QuickJS and Rive load native libraries.
    manifest.attributes("Enable-Native-Access" to "ALL-UNNAMED")
}
tasks.named<Jar>("jar") { enabled = false }
