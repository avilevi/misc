import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The Google Maps key for the Static Maps image. Same gitignored local.properties the
// phone build reads; there is no Maps SDK for Wear OS, so the watch requests a static
// map instead.
val wearMapsApiKey: String = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}.getProperty("MAPS_API_KEY") ?: ""

// The watch app.
//
// `applicationId` is deliberately the phone's, not this module's namespace: the Wearable
// Data Layer routes only between apps that share both an applicationId and a signing
// certificate, and when they differ it fails silently — no error, no log, messages just
// never arrive. The namespace stays separate so the generated R and BuildConfig classes
// do not collide with the app module's.
android {
    namespace = "com.warden.wear"
    compileSdk = 36

    buildFeatures {
        buildConfig = true
        compose = true
    }

    composeOptions {
        // Locked to Kotlin 1.9.23, same as the phone. Wear Compose 1.3.1 is the last
        // line published before the Kotlin 2.x metadata switch, which this compiler
        // cannot read.
        kotlinCompilerExtensionVersion = "1.5.11"
    }

    defaultConfig {
        applicationId = "com.warden"
        // The target device is a Galaxy Watch Ultra on Wear OS 6; Wear OS 5 is API 34.
        minSdk = 34
        targetSdk = 36

        val buildNum = System.getenv("WATCH_BUILD_NUMBER")?.toIntOrNull() ?: 1
        versionCode = buildNum
        versionName = "1.$buildNum"
        buildConfigField("String", "VERSION_NAME", "\"$versionName\"")
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"https://child.nvlf.uk\"")
        buildConfigField("String", "MAPS_API_KEY", "\"$wearMapsApiKey\"")
    }

    signingConfigs {
        create("release") {
            // Same key as the phone APK. The Data Layer checks it, and an update signed
            // with a different key cannot be installed over the existing app.
            storeFile = file(System.getenv("KEYSTORE_PATH") ?: "${System.getProperty("user.home")}/.android-keys/warden-release.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
            keyAlias = System.getenv("KEY_ALIAS") ?: "warden"
            keyPassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            // Moshi needs keep rules, and a broken R8 pass on a parent's only remote
            // view is not worth the size saving.
            isMinifyEnabled = false
        }
        debug {
            // The phone's debug build has this suffix, so the watch's must too or the
            // two debug APKs cannot exchange Data Layer messages.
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
    implementation(project(":core"))

    // ── Wear Compose ──────────────────────────────────────────────────────────
    // 1.3.1 is deliberate: it depends on Compose 1.6.0 (the BOM below supplies 1.6.8)
    // and kotlin-stdlib 1.8.22. Later releases ship Kotlin 2.x metadata that the
    // 1.9.23 compiler refuses to read.
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)

    implementation("androidx.wear.compose:compose-material:1.3.1")
    implementation("androidx.wear.compose:compose-foundation:1.3.1")
    // Deliberately not wear compose-navigation: its swipe-to-dismiss gesture competes
    // with the map's own pan, and the watch has a physical back button. Plain
    // navigation-compose plus an explicit Back chip on the map is the honest trade.
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")

    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    // play-services-wearable still reaches back to Fragment 1.0, and lint refuses the
    // ActivityResult APIs (the notification-permission request) against anything older
    // than 1.3. This app has no fragments; the dependency the API stands on must still
    // be new enough.
    implementation("androidx.fragment:fragment:1.6.2")

    // The hand-off from the phone. Same library on both sides; the Data Layer matches
    // them by applicationId + signing certificate.
    implementation("com.google.android.gms:play-services-wearable:18.2.0")

    // The map. There is no Maps SDK for Wear OS, so the watch asks the Static Maps REST
    // API for a Night-styled image around the fix (BitmapFactory + this URI builder; no
    // extra dependency) and overlays the avatar pin itself.

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")

    testImplementation("junit:junit:4.13.2")
}
