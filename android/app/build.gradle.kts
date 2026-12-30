import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Optional release signing: set these environment variables (CI can provide them
// from GitHub secrets) and the release build is signed with that keystore.
// Without them the release APK is unsigned and CI publishes the debug APK instead.
val signingStoreFile = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val signingStorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
val signingKeyAlias = System.getenv("ANDROID_KEY_ALIAS")
val signingKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")

android {
    namespace = "com.tuancr.idotmatrix"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tuancr.idotmatrix"
        minSdk = 26
        targetSdk = 35
        versionCode = 32
        versionName = "0.9.3"
    }

    signingConfigs {
        if (signingStoreFile != null) {
            create("release") {
                storeFile = File(signingStoreFile)
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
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
}

dependencies {
    // Deliberately framework-only for now (no AndroidX/Compose): smaller APK,
    // faster CI, and the BLE/protocol code ports 1:1 from the Python library.

    testImplementation("junit:junit:4.13.2")
}
