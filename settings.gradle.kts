pluginManagement {
    repositories {
        google()
        // Ahead of Maven Central, which often refuses shared CI runners with HTTP 429; the first
        // repository that has a plugin serves it.
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Robolectric's native-graphics runtime is a 160 MB jar that Maven Central often refuses
        // with HTTP 429 on shared CI runners. Google's mirror of Maven Central serves the same
        // artifacts; it is used for Robolectric's groups only, everything else comes from Central.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralGoogleMirror"
            content { includeGroupByRegex("org\\.robolectric(\\..*)?") }
        }
        mavenCentral()
    }
}

rootProject.name = "TeeVClean"
include(":app")
