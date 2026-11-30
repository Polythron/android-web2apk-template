plugins {
    id("com.android.application")
    // Note: Do NOT apply "org.jetbrains.kotlin.android" on AGP 9.0+
    // Built-in Kotlin support is enabled by default in AGP 9.0+
}

android {
    namespace = "com.template.webview"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.template.webview"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        // Restrict packaged language resources strictly to Polish and English
        resourceConfigurations += listOf("pl", "en")
    }

    buildTypes {
        release {
            // Enable R8 code shrinking, obfuscation, and resource shrinking for minimal APK size
            isMinifyEnabled = true
            isShrinkResources = true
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

    // Note: android.kotlinOptions {} is removed in AGP 9.0+ built-in Kotlin.
    // Kotlin jvmTarget automatically inherits android.compileOptions.targetCompatibility (17).
}

dependencies {
    // Minimal dependency footprint without Material Design library
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
}