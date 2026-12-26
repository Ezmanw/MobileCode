plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.mobilecode"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.mobilecode"
        minSdk = 26
        // Deliberate: apps targeting 29+ may not execute files they downloaded,
        // which is how opencode, git and everything the agent installs run.
        // Termux targets 28 for the same reason. Rules out the Play Store.
        targetSdk = 28
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    // proot is executed as a program, so it has to exist as a real file.
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/*.so" } }
    lint { disable += "ExpiredTargetSdkVersion" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies { testImplementation("junit:junit:4.13.2") }
