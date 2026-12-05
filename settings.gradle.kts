pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral(); maven { url = uri("https://jitpack.io") } }   // jitpack: LibADB (wireless-debugging helper)
}
rootProject.name = "ArmPlay"
include(":app")
include(":libretrodroid")          // ArmPlay's own copy of LibretroDroid (its emulator library), with NetPlay added
