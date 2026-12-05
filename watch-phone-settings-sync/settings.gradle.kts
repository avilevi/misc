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
rootProject.name = "SettingsSync"

// Two APKs and one shared library. Both APKs use the same applicationId and sign with
// the same key: the Wearable Data Layer routes only between apps that share both, and
// when they do not it fails silently — no error, no log, messages just never arrive.
include(":app", ":shared", ":wear")
