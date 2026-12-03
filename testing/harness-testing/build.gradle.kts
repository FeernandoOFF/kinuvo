plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.harness.builtin)
}
