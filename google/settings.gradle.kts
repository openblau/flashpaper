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
