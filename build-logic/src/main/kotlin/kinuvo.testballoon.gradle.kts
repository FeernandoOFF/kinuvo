import org.gradle.api.artifacts.VersionCatalogsExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins {
    id("de.infix.testBalloon")
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

plugins.withId("org.jetbrains.kotlin.multiplatform") {
    extensions.configure<KotlinMultiplatformExtension> {
        sourceSets.named("commonTest") {
            dependencies { implementation(catalog.findLibrary("testballoon-core").get()) }
        }
        sourceSets.matching { it.name == "androidHostTest" }.configureEach {
            dependencies { implementation(catalog.findLibrary("junit4").get()) }
        }
    }
}
plugins.withId("org.jetbrains.kotlin.jvm") {
    dependencies.add("testImplementation", catalog.findLibrary("testballoon-core").get())
}

afterEvaluate {
    extensions.findByType<KotlinMultiplatformExtension>()?.sourceSets?.named("commonTest") {
        kotlin.srcDir(rootProject.file("testing/test-support"))
    }
    extensions.findByType<KotlinJvmProjectExtension>()?.sourceSets?.named("test") {
        kotlin.srcDir(rootProject.file("testing/test-support"))
    }
}

// A module whose only suites are env-gated Live checks discovers no tests when they are disabled.
tasks.withType<Test>().configureEach { failOnNoDiscoveredTests = false }
