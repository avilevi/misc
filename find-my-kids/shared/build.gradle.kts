plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// The snapshot protocol, shared so the phone and the watch cannot drift on field names
// or on what a snapshot means.
android {
    namespace = "com.avilevi.findmykids.shared"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation("com.google.android.gms:play-services-wearable:18.2.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")

    testImplementation("junit:junit:4.13.2")
    // The real org.json, so the codec tests exercise the actual parser rather than the
    // android.jar stub that returns defaults.
    testImplementation("org.json:json:20240303")
}
