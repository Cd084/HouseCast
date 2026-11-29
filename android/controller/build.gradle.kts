import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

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
    namespace = "ca.housecast.controller"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "ca.housecast.controller"
        // Runs on your everyday phone, not the old node phones.
        minSdk = 26
        targetSdk = 36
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
