// Toolchain deliberately matches ~/git/NovaLife/novalife-unified-inbox — the proven
// pairing of Kotlin 1.9.23 with Compose compiler extension 1.5.11 and Compose BOM
// 2024.06.00. Those three are version-locked to each other: bump them together or not
// at all.
plugins {
    id("com.android.application") version "8.9.1" apply false
    id("com.android.library") version "8.9.1" apply false
    id("org.jetbrains.kotlin.android") version "1.9.23" apply false
}
