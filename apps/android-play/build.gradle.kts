plugins {
    id("kinuvo.android-app")
}

android {
    namespace = "dev.kinuvo.android"
    defaultConfig {
        applicationId = "com.feernandooff.kinuvo"
        versionName = providers.gradleProperty("versionName").getOrElse("0.1.0")
        versionCode = providers.gradleProperty("versionCode").map(String::toInt).getOrElse(2)
        targetSdk = 36
    }
}

dependencies {
    implementation(projects.client.ui)
    implementation(projects.apps.androidEmbedded)
    implementation(libs.activity.compose)
    implementation(libs.opentelemetry.api.incubator)
}
