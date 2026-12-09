plugins {
    id("com.android.application")
    id("kinuvo.compose")
    id("kinuvo.base")
}

android {
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        minSdk = 26
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    sourceSets.named("main") {
        java.directories.add("src")
        kotlin.directories.add("src")
        manifest.srcFile("src/AndroidManifest.xml")
        res.directories.add("res")
        jniLibs.directories.add("jniLibs")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}
