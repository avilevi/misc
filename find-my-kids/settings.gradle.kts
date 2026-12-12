pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "FindMyKids"

// Two APKs (phone, watch) that share an applicationId and a signing key: the Wearable
// Data Layer routes only between apps that share both, and when they differ it fails
// silently — no error, no log, messages just never arrive.
include(":app", ":shared", ":wear")
