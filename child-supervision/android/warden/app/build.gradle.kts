import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The server the app talks to. Overridable at runtime in Settings so the same APK can
// point at a local instance during development.
val defaultServerUrl = "https://child.nvlf.uk"

// The Google Maps SDK key lives in local.properties (gitignored), never in git. It must
// be restricted to this package and the release signing certificate; see README.
val mapsApiKey: String = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}.getProperty("MAPS_API_KEY") ?: ""

android {
    namespace = "com.warden"
    compileSdk = 36

    buildFeatures {
        buildConfig = true
        compose = true
    }

    composeOptions {
        // Locked to Kotlin 1.9.23. Changing this without changing the Kotlin version
        // in the root build file breaks the build.
        kotlinCompilerExtensionVersion = "1.5.11"
    }

    defaultConfig {
        applicationId = "com.warden"
        minSdk = 26
        // 36 is required, not cosmetic: the whole foreground-service design (the type
        // union, the background-start restrictions, the boot-receiver limits) is
        // specified against targetSdk 34+ behaviour.
        targetSdk = 36

        val buildNum = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 1
        val major = System.getenv("VERSION_MAJOR") ?: "1"
        versionCode = buildNum
        versionName = "$major.$buildNum"
        buildConfigField("String", "VERSION_NAME", "\"$versionName\"")
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"$defaultServerUrl\"")
        manifestPlaceholders["MAPS_API_KEY"] = mapsApiKey
    }

    signingConfigs {
        create("release") {
            // The keystore lives outside the repo on purpose. A forged update signed
            // with a leaked key would inherit a persistent mic-capable foreground
            // service on the child's phone, so this one is not committed.
            storeFile = file(System.getenv("KEYSTORE_PATH") ?: "${System.getProperty("user.home")}/.android-keys/warden-release.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
            keyAlias = System.getenv("KEY_ALIAS") ?: "warden"
            keyPassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            // Left off deliberately: osmdroid and Moshi both need keep rules, and
            // getting R8 wrong on the one app that must never crash is a bad trade.
            isMinifyEnabled = false
        }
        debug {
            applicationIdSuffix = ".debug"
            // A debug build and a release build can be installed side by side, which
            // matters when one phone is the child's and testing must not clobber it.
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

    testOptions {
        unitTests {
            // Robolectric needs the merged resources to inflate anything, and the
            // default-value fallback keeps an incidental platform call from failing a
            // test that is not about that call.
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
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
    // The REST client, socket, audio frame/player, DTOs and prefs. Shared with the watch
    // app so the two clients cannot drift apart on refresh-token or handshake rules.
    implementation(project(":core"))

    // ── Wear OS hand-off ──────────────────────────────────────────────────────
    // Used to send the watch its config and to hear its acknowledgement. The watch app
    // shares this applicationId and signing key; without both, the Data Layer silently
    // drops everything.
    implementation("com.google.android.gms:play-services-wearable:18.2.0")

    // ── Compose ───────────────────────────────────────────────────────────────
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")

    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.navigation:navigation-compose:2.7.7")

    // ── Lifecycle / ViewModel ─────────────────────────────────────────────────
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    // LifecycleService gives MonitorService a lifecycle scope for its collectors, so
    // tearing the socket down on destroy is a lifecycle concern rather than manual
    // bookkeeping.
    implementation("androidx.lifecycle:lifecycle-service:2.7.0")

    implementation("androidx.core:core-ktx:1.13.1")

    // ── Networking ────────────────────────────────────────────────────────────
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.moshi:moshi:1.15.1")
    implementation("com.squareup.moshi:moshi-kotlin:1.15.1")

    // ── Storage ───────────────────────────────────────────────────────────────
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // ── Map ───────────────────────────────────────────────────────────────────
    // Google Maps with the Night style, matching the reference app. This replaced
    // osmdroid: every keyless dark provider was monochrome, and the Esri dark raster
    // stopped at zoom 16 (placeholder tiles deeper), so the map was grey and pixelated
    // when zoomed. The key is injected from local.properties (MAPS_API_KEY).
    implementation("com.google.android.gms:play-services-maps:19.0.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    // ── Tests ─────────────────────────────────────────────────────────────────
    // JVM unit tests only — no instrumentation, so the suite runs without a connected
    // device. That matters here: the phone that would have to be plugged in is the
    // child's.
    testImplementation("junit:junit:4.13.2")
    // Robolectric provides a real Android runtime on the JVM, which is what makes the
    // SQLite outbox and the Context-dependent permission checks testable at all.
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test:core:1.6.1")
    // A real HTTP server in-process, so the client's actual request behaviour can be
    // asserted — which headers it sends, and whether it retries. The bug this exists to
    // prevent was in exactly that layer and was invisible to unit tests of the parsing.
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
