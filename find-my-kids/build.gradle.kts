// Same proven pairing as child-supervision / NovaLife / Settings Sync: Kotlin 1.9.23 is
// locked to Compose compiler extension 1.5.11 and Compose BOM 2024.06.00. Bump them
// together or not at all.
plugins {
    id("com.android.application") version "8.9.1" apply false
    id("com.android.library") version "8.9.1" apply false
    id("org.jetbrains.kotlin.android") version "1.9.23" apply false
}
