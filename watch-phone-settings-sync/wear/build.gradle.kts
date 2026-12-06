plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The watch app.
//
// `applicationId` is deliberately the phone's, not this module's namespace: the Wearable
// Data Layer routes only between apps that share both an applicationId and a signing
// certificate, and when they differ it fails silently — no error, no log, nothing
// arrives. The namespace stays separate so the generated R and BuildConfig classes do
// not collide with the app module's.
android {
    namespace = "com.avilevi.settingssync.wear"
    compileSdk = 36

    buildFeatures {
        compose = true
    }
    composeOptions {
        // Locked to Kotlin 1.9.23. Wear Compose 1.3.1 is the last line published before
        // the Kotlin 2.x metadata switch, which this compiler cannot read.
        kotlinCompilerExtensionVersion = "1.5.11"
    }

    defaultConfig {
        applicationId = "com.avilevi.settingssync"
        // The Pixel Watch 5 runs Wear OS 6. Wear's own mode APIs are present well
        // before this; the floor is simply the watch this was built for.
        minSdk = 34
        targetSdk = 36

        val buildNum = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 1
        versionCode = buildNum
        versionName = "1.$buildNum"
    }

    signingConfigs {
        create("release") {
            // Same key and applicationId as the phone APK. Both are load-bearing.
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
            // Matches the phone's debug suffix or the two debug APKs could not talk.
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

    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)

    implementation("androidx.wear.compose:compose-material:1.3.1")
    implementation("androidx.wear.compose:compose-foundation:1.3.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")

    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")

    implementation("com.google.android.gms:play-services-wearable:18.2.0")

    // The Wear SDK (`com.google.wear.*`) is a system shared library on the watch,
    // declared in the manifest as <uses-library android:name="wear-sdk">. This jar is
    // compileOnly and is never packaged; at runtime the watch supplies the classes.
    compileOnly(files("libs/wear-sdk.jar"))

    testImplementation("junit:junit:4.13.2")
}
