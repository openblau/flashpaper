pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Cold builds on the shared runners hit Maven Central's rate limit on
        // Robolectric's native runtime. Try Google's Central mirror for this group.
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                content { includeGroup("org.robolectric") }
            }
        }
        mavenCentral()
    }
}

rootProject.name = "Flashpaper"

include(
    ":core:model",
    ":core:design",
    ":core:haptics",
    ":core:crypto",
    ":core:metadata",
    ":core:fx",
    ":core:sensors",
    ":core:music",
    ":core:camera",
    ":core:editor",
    ":core:pairing",
    ":core:cloud",
    ":feature:auth",
    ":feature:camera",
    ":feature:playback",
    ":feature:groups",
    ":feature:menu",
    ":feature:saved",
    ":feature:messages",
    ":app",
)
