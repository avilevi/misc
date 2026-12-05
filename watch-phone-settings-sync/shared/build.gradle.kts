plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// The protocol, the last-writer-wins state machine and the Data Layer client. Library
// rather than a copy in each app, because the phone and the watch must agree exactly on
// what "newer" means and on how Sleep couples to Do Not Disturb — two copies agree only
// until someone edits one of them.
android {
    namespace = "com.avilevi.settingssync.shared"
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
    // DataMap is the wire format; DataClient/MessageClient live here too.
    implementation("com.google.android.gms:play-services-wearable:18.2.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")

    testImplementation("junit:junit:4.13.2")
}
