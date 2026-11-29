import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing key, kept out of git. Android only installs an update over
// an existing copy if it's signed with the same key.
val keyProps = Properties().apply {
    val f = rootProject.file("key.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Version comes from the git tag in CI (vX.Y.Z); local builds are 0.0.0-dev.
val hcVersionName: String = (project.findProperty("hcVersion") as String?)?.removePrefix("v") ?: "0.0.0-dev"
val hcVersionCode: Int = hcVersionName.substringBefore("-").split(".").let { p ->
    val n = p.map { it.toIntOrNull() ?: 0 } + listOf(0, 0, 0)
    n[0] * 10000 + n[1] * 100 + n[2]
}.coerceAtLeast(1)

android {
    namespace = "ca.housecast.node"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "ca.housecast.node"
        // Old phones are the whole point: Android 5.0+. No AndroidX/Compose,
        // just platform APIs, so nothing drags minSdk up.
        minSdk = 21
        // Kept at 34 on purpose: apps targeting 35+ may not start a
        // media-playback foreground service from BOOT_COMPLETED, and a node
        // must come back by itself after a power cut.
        targetSdk = 34
        // CI passes the release tag: -PhcVersion=0.3.0 -> versionName 0.3.0, versionCode 300.
        versionCode = hcVersionCode
        versionName = hcVersionName
    }

    signingConfigs {
        if (keyProps.containsKey("storeFile")) {
            create("release") {
                storeFile = file(keyProps.getProperty("storeFile"))
                storePassword = keyProps.getProperty("storePassword")
                keyAlias = keyProps.getProperty("keyAlias")
                keyPassword = keyProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        // targetSdk 34 is deliberate (see above).
        disable += "OldTargetApi"
        disable += "ExpiredTargetSdkVersion"
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
