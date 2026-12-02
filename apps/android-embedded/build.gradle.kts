plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { android() }

dependencies {
    "commonMainImplementation"(projects.libs.tailcat)
    "commonMainImplementation"(projects.client.app)
    "commonMainImplementation"(projects.server.embedded)
    "commonMainImplementation"(projects.plugins.exec)
    "commonMainImplementation"(projects.harness.acp)
    "commonMainImplementation"(libs.koin.android)
}
