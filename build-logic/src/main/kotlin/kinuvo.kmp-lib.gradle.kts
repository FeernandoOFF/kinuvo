import org.gradle.api.artifacts.VersionCatalogsExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("kinuvo.base")
}

extensions.create<KinuvoKmpExtension>("kinuvo", project)

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

kotlin {
    jvmToolchain(25)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmAndAndroid") { withJvm(); withCompilations { it.platformType == KotlinPlatformType.androidJvm } }
            group("jvmAndMobile") { withJvm(); withCompilations { it.platformType == KotlinPlatformType.androidJvm }; withIosArm64(); withIosSimulatorArm64() }
            group("iosAndWeb") { withIosArm64(); withIosSimulatorArm64(); withJs(); withWasmJs() }
        }
    }
    sourceSets.configureEach { useFlatLayout(project) }
}

dependencies {
    "commonMainImplementation"(catalog.findLibrary("kotlinx-serialization-json").get())
    "commonTestImplementation"(kotlin("test"))
}

afterEvaluate { checkFlatLayout(kotlin.sourceSets.names) }
