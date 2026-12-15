// The invocation contract between gateways and a Server (ADR 0051): invoke an operation or open a view with an opaque credential.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.protocol)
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

val schemaDir = rootProject.layout.projectDirectory.dir("protocol/schema")
val schemaCompilation = kotlin.jvm().compilations.getByName("test")

fun JavaExec.schemaFiles(mode: String) {
    group = "verification"
    classpath(schemaCompilation.output.allOutputs, schemaCompilation.runtimeDependencyFiles)
    mainClass = "kinuvo.protocol.schema.SchemaFilesKt"
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
    args(mode, schemaDir.asFile.absolutePath)
}

tasks.register<JavaExec>("generateSchemas") {
    description = "Writes protocol/schema; -PreleaseSchemas also records the released baseline."
    schemaFiles(if (providers.gradleProperty("releaseSchemas").isPresent) "release" else "generate")
}

tasks.register<JavaExec>("checkSchemas") {
    description = "Fails when protocol/schema is out of date or breaks the released baseline."
    schemaFiles("check")
}
