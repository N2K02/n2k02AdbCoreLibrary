pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral(); maven { url = uri("https://jitpack.io") } }
}
rootProject.name = "n2k02AdbCoreLibrary"
include(":adb-core")

// Closed test-only consumer; it is never included in the published library.
if (providers.gradleProperty("withNativeSmoke").orNull == "true") include(":native-smoke")
