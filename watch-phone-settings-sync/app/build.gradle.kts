plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.avilevi.settingssync.app"
    compileSdk = 36

    buildFeatures {
        compose = true
    }
    composeOptions {
        // Locked to Kotlin 1.9.23 in the root build file.
        kotlinCompilerExtensionVersion = "1.5.11"
    }

    defaultConfig {
        // Also the watch APK's applicationId. The Wearable Data Layer routes only
        // between apps that share both the applicationId and the signing certificate.
        applicationId = "com.avilevi.settingssync"
        minSdk = 26
        targetSdk = 36

        val buildNum = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 1
        versionCode = buildNum
        versionName = "1.$buildNum"
    }

    signingConfigs {
        create("release") {
            // Outside the repo, shared with the watch APK. A different key means the
            // Data Layer silently stops delivering between the two apps.
            storeFile = file(
                System.getenv("KEYSTORE_PATH")
                    ?: "${System.getProperty("user.home")}/.android-keys/settings-sync-release.jks",
            )
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
            keyAlias = System.getenv("KEY_ALIAS") ?: "settings-sync"
            keyPassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
        debug {
            // The watch module uses the same suffix, so two debug APKs still share an
            // applicationId and can exchange Data Layer items while developing.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/{AL2.0,LGPL2.1}",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
        )
    }
}

dependencies {
    implementation(project(":shared"))
    implementation("com.google.android.gms:play-services-wearable:18.2.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
}
