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
        // The Android part of the rustls-platform-verifier crate, which is not on Maven Central. Its
        // repository is a folder on a branch; the commit in the address keeps the files the same.
        // Only this module comes from there, and from nowhere else (app/build.gradle.kts checks it).
        exclusiveContent {
            forRepository {
                maven(
                    "https://raw.githubusercontent.com/rustls/rustls-platform-verifier/" +
                        "1aa691352a5e0c215210dfc9a3c2f2078639dc91/android-release-support/maven/",
                ) {
                    metadataSources { mavenPom() }
                }
            }
            filter { includeModule("org.rustls", "rustls-platform-verifier") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "tasty-android"
include(":app")
