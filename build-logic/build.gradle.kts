plugins {
    `kotlin-dsl`
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(libs.plugin.testballoon)
    implementation(libs.plugin.kotlin)
    implementation(libs.plugin.kotlin.serialization)
    implementation(libs.plugin.kotlin.compose)
    implementation(libs.plugin.android)
    implementation(libs.plugin.compose)
    implementation(libs.plugin.compose.hot.reload)
    implementation(libs.plugin.nucleus)
    implementation(libs.plugin.spring.boot)
    implementation(libs.plugin.ksp)
    implementation(libs.plugin.room)
    testImplementation(kotlin("test-junit"))
}
