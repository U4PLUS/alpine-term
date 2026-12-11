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
        versionCode = 14
        versionName = "0.4.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Two independent apps: the PRoot container and the QEMU virtual machine share the
    // terminal UI but nothing else, so each ships only its own payload (a QEMU-only
    // build carries no PRoot bootstrap/rootfs, and the PRoot build carries no QEMU).
    flavorDimensions += "mode"
    productFlavors {
        create("proot") {
            dimension = "mode"
            applicationId = "com.u4plus.alpterm"
            versionNameSuffix = "-proot"
            resValue("string", "app_name", "Alpine Term")
            buildConfigField("boolean", "WITH_PROOT", "true")
            buildConfigField("boolean", "WITH_QEMU", "false")
            buildConfigField("boolean", "ROOTFS_MODE", "false")
        }
        create("qemu") {
            dimension = "mode"
            applicationId = "com.u4plus.alpterm.qemu"
            versionNameSuffix = "-qemu"
            resValue("string", "app_name", "Alpine Term QEMU")
            buildConfigField("boolean", "WITH_PROOT", "false")
            buildConfigField("boolean", "WITH_QEMU", "true")
            buildConfigField("boolean", "ROOTFS_MODE", "false")
        }
        // aarch64 guest on the same machine as the host: no firmware, no ISO and no
        // installer session. The disk is an ext4 image baked from the Alpine
        // minirootfs and booted with -M virt + -kernel/-initrd.
        create("qemu64") {
            dimension = "mode"
            applicationId = "com.u4plus.alpterm.qemu64"
            versionNameSuffix = "-qemu64"
            resValue("string", "app_name", "Alpine Term QEMU")
            buildConfigField("boolean", "WITH_PROOT", "false")
            buildConfigField("boolean", "WITH_QEMU", "true")
            buildConfigField("boolean", "ROOTFS_MODE", "true")
        }
    }

    buildFeatures { buildConfig = true }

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
