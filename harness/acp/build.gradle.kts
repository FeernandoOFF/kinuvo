plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

dependencies {
    "commonMainImplementation"(projects.harness.api)
    "commonMainImplementation"(libs.acp)
    "jvmTestImplementation"(projects.testing.harnessTesting)
    "jvmTestImplementation"(libs.slf4j.api)
}
