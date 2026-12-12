plugins {
    id("kinuvo.kmp-lib")
    id("com.google.devtools.ksp")
    id("androidx.room")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }
    sourceSets {
        commonMain {
            dependencies {
                api(projects.protocol)
                implementation(libs.room.runtime)
                implementation(libs.sqlite.bundled)
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        jvmTest {
            dependencies {
                implementation(libs.room.testing)
            }
        }
    }
}

room { schemaDirectory("$projectDir/schemas") }

dependencies {
    listOf("kspJvm", "kspAndroid", "kspIosArm64", "kspIosSimulatorArm64").forEach { add(it, libs.room.compiler) }
}
