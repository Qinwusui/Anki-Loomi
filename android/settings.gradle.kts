pluginManagement {
    repositories { google {
        content {
            includeGroupByRegex("com[.]android.*")
            includeGroupByRegex("androidx.*")
            includeGroupByRegex("com[.]google[.]android.*")
            includeGroupByRegex("com[.]google[.]testing.*")
        }
    }; mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google {
        content {
            includeGroupByRegex("com[.]android.*")
            includeGroupByRegex("androidx.*")
            includeGroupByRegex("com[.]google[.]android.*")
            includeGroupByRegex("com[.]google[.]mlkit.*")
            includeGroupByRegex("com[.]google[.]firebase.*")
            includeGroupByRegex("com[.]google[.]testing.*")
        }
    }; mavenCentral() }
}
rootProject.name = "Loomi"
include(
    ":core:model",
    ":core:designsystem",
    ":core:datastore",
    ":core:database",
    ":core:network",
    ":core:webrtc",
    ":core:sync",
    ":feature:auth",
    ":feature:home",
    ":feature:decision",
    ":feature:chat",
    ":feature:plaza",
    ":feature:finance",
    ":feature:anniversary",
    ":feature:settings",
    ":app",
)
