plugins {
    id("kinuvo.kmp-lib")
    id("kinuvo.compose")
}

kinuvo { wasmJsApp() }

dependencies {
    "commonMainImplementation"(projects.client.ui)
}
