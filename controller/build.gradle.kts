plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jeridj1.remotedroid.controller"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jeridj1.remotedroid.controller"
        minSdk = 31
        targetSdk = 32
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core"))

    testImplementation("junit:junit:4.13.2")
}
