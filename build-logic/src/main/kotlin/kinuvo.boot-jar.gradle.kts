// An executable jar with nested dependency jars (Spring Boot loader layout), which scripts/package-natives.py prunes.
plugins {
    id("org.springframework.boot")
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "${project.name}-jvm-executable.jar"
}
tasks.named<Jar>("jar") { enabled = false }
