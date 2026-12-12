plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "tools.fmc.aichat"
    compileSdk = 36

    defaultConfig {
        applicationId = "tools.fmc.aichat"
        minSdk = 31
        targetSdk = 36
        versionCode = 16
        versionName = "3.4-en"
    }

    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
