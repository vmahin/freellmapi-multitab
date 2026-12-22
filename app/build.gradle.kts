import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing comes from environment variables or a gitignored keystore.properties
// at the repo root. When none are present the release build is left unsigned.
// Note: `java.util.Properties()` cannot be written inline here — `java` resolves to
// Gradle's java extension inside a Kotlin build script — so import Properties.
val signingProps = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.exists()) propsFile.inputStream().use { load(it) }
}

fun signingValue(envName: String, propName: String): String? =
    (System.getenv(envName) ?: signingProps.getProperty(propName))?.trim()?.takeIf { it.isNotEmpty() }

val releaseStoreFile = signingValue("FREELLM_STORE_FILE", "storeFile")?.let { file(it) }?.takeIf { it.exists() }
val releaseStorePassword = signingValue("FREELLM_STORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("FREELLM_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("FREELLM_KEY_PASSWORD", "keyPassword")
val hasReleaseSigning = releaseStoreFile != null && releaseStorePassword != null &&
    releaseKeyAlias != null && releaseKeyPassword != null

android {
    namespace = "com.freellmapi.multitab"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.freellmapi.multitab"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "1.3.1"
    }

    buildFeatures {
        buildConfig = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    // Task 6: DrawerLayout + NavigationView (Material Components).
    // Pulls in AppCompat, androidx.drawerlayout, coordinatorlayout, recyclerview.
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
}
