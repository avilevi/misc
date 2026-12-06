plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Everything both apps need: the REST client, the socket, the audio frame/player, the
// DTOs and the preferences. Library rather than a copy in each module, because the
// refresh-token rules and the WebSocket handshake discipline are contracts — the phone
// and the watch have to behave identically, and two copies agree only until someone
// edits one of them.
android {
    namespace = "com.warden.core"
    compileSdk = 36

    defaultConfig {
        // The lower of the two consumers (the phone is 26, the watch 34).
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
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.moshi:moshi:1.15.1")
    implementation("com.squareup.moshi:moshi-kotlin:1.15.1")
    // `api`, not `implementation`: Prefs is this module's public surface, and consumers
    // must be able to resolve the DataStore types in its signatures.
    api("androidx.datastore:datastore-preferences:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
