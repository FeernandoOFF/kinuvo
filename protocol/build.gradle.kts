plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(libs.kotlinx.serialization.json)
                api(libs.kotlinx.coroutines.core)
            }
        }
        jvmTest {
            dependencies {
                implementation(libs.json.schema.validator)
            }
        }
    }
}

val schemaDir = layout.projectDirectory.dir("schema")
val schemaCompilation = kotlin.jvm().compilations.getByName("test")

fun JavaExec.schemaFiles(mode: String) {
    group = "verification"
    classpath(schemaCompilation.output.allOutputs, schemaCompilation.runtimeDependencyFiles)
    mainClass = "kinuvo.protocol.schema.SchemaFilesKt"
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
    args(mode, schemaDir.asFile.absolutePath)
}

tasks.register<JavaExec>("generateSchemas") {
    description = "Writes protocol/schema; -PreleaseSchemas also records it as the released baseline."
    schemaFiles(if (providers.gradleProperty("releaseSchemas").isPresent) "release" else "generate")
}

val checkSchemas = tasks.register<JavaExec>("checkSchemas") {
    description = "Fails when protocol/schema is out of date or breaks the released baseline."
    schemaFiles("check")
}

tasks.named("jvmTest") { dependsOn(checkSchemas) }
