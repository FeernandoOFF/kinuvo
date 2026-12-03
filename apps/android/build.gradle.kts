plugins {
    id("kinuvo.android-app")
}

android {
    namespace = "dev.kinuvo.android"
    defaultConfig {
        applicationId = "com.feernandooff.kinuvo.full"
        // CI passes -PversionName / -PversionCode for releases.
        versionName = providers.gradleProperty("versionName").getOrElse("0.1.0-dev")
        versionCode = providers.gradleProperty("versionCode").map(String::toInt).getOrElse(1)
    }
}

dependencies {
    implementation(projects.client.ui)
    implementation(projects.apps.androidEmbedded)
    implementation(projects.client.ui.androidComputer)
    implementation(libs.activity.compose)
}
