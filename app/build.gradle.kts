plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.u4plus.alpterm"
    compileSdk = 34
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "com.u4plus.alpterm"
        minSdk = 26
        targetSdk = 28
        versionCode = 11
        versionName = "0.2.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("keystore/alpterm.jks")
            storePassword = "alpterm"
            keyAlias = "alpterm"
            keyPassword = "alpterm"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    androidResources {
        noCompress += listOf("gz", "tar", "bin")
    }

    lint {
        // targetSdk 28 is a hard requirement (exec from the app data directory), so the
        // Play Store target-API check is expected and must not abort the release build.
        disable += "ExpiredTargetSdkVersion"
    }

    packaging {
        resources.excludes += setOf("META-INF/*.version", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

dependencies {
    implementation(project(":terminal-view"))
}
