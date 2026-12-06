import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.avilevi.scanner"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.avilevi.scanner"

        // 29 rather than the 26 NovaLife uses: ImageDecoder (API 28+) is then available
        // unconditionally, and this app decodes on every single path. See the note in
        // data/Bitmaps.kt for why BitmapFactory is never an option here.
        minSdk = 29
        targetSdk = 36

        // Versioning is wired from the start even though only debug builds are used, so
        // versionCode is monotonic whenever a release is wanted. Nothing else reads these
        // yet — there is no server and no updater in this app.
        val buildNum = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 1
        val major = System.getenv("VERSION_MAJOR") ?: "1"
        versionCode = buildNum
        versionName = "$major.$buildNum"
    }

    buildFeatures {
        compose = true
    }

    buildTypes {
        // Deliberately unsigned and unminified. This app is verified on the device with
        // debug APKs, the same arrangement as parking-reminder; a release keystore in
        // ~/.android-keys/ is a separate decision that has not been made.
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            // The engine under scan/ is deliberately free of Android types so it tests as
            // plain JVM code. This is for the few data-layer tests that touch a class the
            // android.jar stubs out, so they get a default value instead of an exception.
            isReturnDefaultValues = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // The engine is plain Kotlin over IntArray, so its tests need nothing else: no
    // Robolectric, no device, seconds to run. That is the whole reason the engine is
    // shaped the way it is.
    testImplementation("junit:junit:4.13.2")

    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")

    // FileProvider only, for handing a finished PDF to the share sheet.
    implementation("androidx.core:core-ktx:1.13.1")

    // Settings. A scanner has few, but they outlive the process.
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // The document records on disk. Moshi rather than org.json because org.json is a
    // *stub* under plain JUnit — it throws on first use — which would drag Robolectric
    // into tests that otherwise need nothing.
    implementation("com.squareup.moshi:moshi:1.15.1")
    implementation("com.squareup.moshi:moshi-kotlin:1.15.1")

    // CameraX. 1.6.2, the current stable. The 1.4.2 ceiling that applies to NovaLife and
    // Warden is a Kotlin-metadata limit, not a CameraX one — from 1.5.0-beta01 the
    // release notes say "Projects released with Kotlin 2.0 require KGP 2.0.0 or newer to
    // be consumed", which is exactly why this project is on 2.4.20.
    //
    // camera-view is kept for PreviewView even though it drags in appcompat: it is what
    // provides use-case ViewPorts and the sensor-to-view transform, and getting the
    // preview and the captured still to agree about the frame is the hardest part of this
    // app. camera-video, camera-extensions and camera-effects are all deliberately absent.
    val camerax = "1.6.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // Coroutines, for moving detection off the analysis thread.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
