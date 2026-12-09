import org.gradle.api.artifacts.VersionCatalogsExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("kinuvo.base")
    id("kinuvo.testballoon")
}

extensions.create<KinuvoKmpExtension>("kinuvo", project)

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

kotlin {
    jvmToolchain(25)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmAndAndroid") { withJvm(); withCompilations { it.platformType == KotlinPlatformType.androidJvm } }
            group("jvmAndMobile") { withJvm(); withCompilations { it.platformType == KotlinPlatformType.androidJvm }; withIos() }
            group("iosAndWeb") { withIos(); withJs(); withWasmJs() }
        }
    }
    sourceSets.configureEach { useFlatLayout(project) }
}

kotlin.sourceSets {
    commonMain { dependencies { implementation(catalog.findLibrary("kotlinx-serialization-json").get()) } }
    commonTest { dependencies { implementation(kotlin("test")) } }
}

afterEvaluate {
    // A group's code is visible to the narrower groups inside it: iOS and JVM+Android sit inside JVM+mobile, iOS inside iOS+web.
    for (suffix in listOf("Main", "Test")) {
        val sets = kotlin.sourceSets
        val mobile = sets.findByName("jvmAndMobile$suffix")
        val ios = sets.findByName("ios$suffix")
        if (mobile != null) {
            sets.findByName("jvmAndAndroid$suffix")?.dependsOn(mobile)
            ios?.dependsOn(mobile)
        }
        sets.findByName("iosAndWeb$suffix")?.let { ios?.dependsOn(it) }
    }
    checkFlatLayout(kotlin.sourceSets.names)
}
