plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.omnibud.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.omnibud.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 5
        versionName = "1.2.2"
    }

    val localKeystore = file("../omnibud-release.jks")
    val ksPass = System.getenv("OMNIBUD_KEYSTORE_PASSWORD")
    val ksAlias = System.getenv("OMNIBUD_KEY_ALIAS") ?: "omnibud"
    val ksKeyPass = System.getenv("OMNIBUD_KEY_PASSWORD") ?: ksPass
    val hasReleaseSigning = localKeystore.exists() && !ksPass.isNullOrBlank()
    signingConfigs {
        if (hasReleaseSigning) {
            create("localRelease") {
                storeFile = localKeystore
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksKeyPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("localRelease")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    // Networking & JSON (MediaCodec audio/opus is built into Android, zero decoder dependency)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
