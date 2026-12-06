plugins {
    id("com.android.application") version "8.9.1" apply false

    // 2.4.20 rather than the 1.9.23 pin that NovaLife and Warden still carry, copied from
    // parking-reminder where the change was made and paid for. Its build file records the
    // reason: the old pin refuses to read Kotlin 2.x metadata, which cost two dependency
    // upgrades there. Here the same wall would stop CameraX at 1.4.2 — everything from
    // 1.5.0 on is published with Kotlin 2.0 metadata. "It is not that those libraries were
    // wrong; the compiler was old."
    //
    // The Compose compiler now ships inside Kotlin, so the version triple this project
    // would otherwise have to keep in step (Kotlin / compiler extension / BOM) is gone and
    // there is no composeOptions block in :app.
    id("org.jetbrains.kotlin.android") version "2.4.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
}
