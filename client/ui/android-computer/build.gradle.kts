plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { android() }

dependencies {
    "commonMainApi"(projects.client.app)
    "commonMainImplementation"(libs.koin.android)
}
