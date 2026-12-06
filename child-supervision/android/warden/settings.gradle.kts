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
rootProject.name = "Warden"

// Two APKs and one shared library. The watch app is a separate application because it is
// installed on a different device, but it shares the applicationId — the Wearable Data
// Layer routes only between apps that share both the applicationId and the signing key.
include(":app", ":core", ":wear")
