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

tasks.register("generateSchemas") {
    group = "verification"
    description = "Writes protocol/schema; -PreleaseSchemas also records the released baseline."
    dependsOn(":protocol:runtime:generateSchemas")
}

val checkSchemas = tasks.register("checkSchemas") {
    group = "verification"
    description = "Fails when protocol/schema is out of date or breaks the released baseline."
    dependsOn(":protocol:runtime:checkSchemas")
}

tasks.named("jvmTest") { dependsOn(checkSchemas) }
