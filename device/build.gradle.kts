plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jeridj1.remotedroid.device"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jeridj1.remotedroid.device"
        minSdk = 31
        targetSdk = 32
        versionCode = 1
        versionName = "0.1.0"
    }

    androidResources {
        // The bundled Tailscale archive is already gzip, so deflating it again costs build time
        // and memory for no gain. It is stored in the APK as-is.
        noCompress += "tgz"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core"))
}
