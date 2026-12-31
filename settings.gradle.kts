import org.gradle.api.initialization.resolve.RepositoriesMode

pluginManagement {
    val offlineMavenRepoPath = providers.environmentVariable("PASSVAULT_OFFLINE_MAVEN_REPO").orNull
        ?: providers.gradleProperty("passvault.offlineMavenRepo").orNull
    val offlineMavenRepoDir = offlineMavenRepoPath
        ?.takeIf { it.isNotBlank() }
        ?.let { file(it) }
        ?.takeIf { it.isDirectory }
    val offlineOnly = providers.environmentVariable("PASSVAULT_OFFLINE_ONLY").orNull.equals("true", ignoreCase = true)
        || providers.gradleProperty("passvault.offlineOnly").orNull.equals("true", ignoreCase = true)

    repositories {
        if (offlineMavenRepoDir != null) {
            maven {
                name = "PassVaultOfflineRepo"
                url = uri(offlineMavenRepoDir)
                metadataSources {
                    gradleMetadata()
                    mavenPom()
                    artifact()
                }
            }
        }
        if (!offlineOnly) {
            google {
                content {
                    includeGroupByRegex("com\\.android.*")
                    includeGroupByRegex("com\\.google.*")
                    includeGroupByRegex("androidx.*")
                }
            }
            maven {
                name = "GoogleMavenCentralMirror"
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            }
            mavenCentral()
            gradlePluginPortal()
        }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)

    val offlineMavenRepoPath = providers.environmentVariable("PASSVAULT_OFFLINE_MAVEN_REPO").orNull
        ?: providers.gradleProperty("passvault.offlineMavenRepo").orNull
    val offlineMavenRepoDir = offlineMavenRepoPath
        ?.takeIf { it.isNotBlank() }
        ?.let { file(it) }
        ?.takeIf { it.isDirectory }
    val offlineOnly = providers.environmentVariable("PASSVAULT_OFFLINE_ONLY").orNull.equals("true", ignoreCase = true)
        || providers.gradleProperty("passvault.offlineOnly").orNull.equals("true", ignoreCase = true)

    repositories {
        if (offlineMavenRepoDir != null) {
            maven {
                name = "PassVaultOfflineRepo"
                url = uri(offlineMavenRepoDir)
                metadataSources {
                    gradleMetadata()
                    mavenPom()
                    artifact()
                }
            }
        }
        if (!offlineOnly) {
            google()
            maven {
                name = "GoogleMavenCentralMirror"
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            }
            mavenCentral()
        }
    }
}

rootProject.name = "passvault"

val customBuildCacheDir = providers.environmentVariable("PASSVAULT_GRADLE_BUILD_CACHE_DIR").orNull
    ?.takeIf { it.isNotBlank() }
if (customBuildCacheDir != null) {
    buildCache {
        local {
            directory = file(customBuildCacheDir)
        }
    }
}

include(
    ":app-android",
    ":app-desktop",
    ":app-cli",
    ":core:devtools",
    ":core:mcp",
    ":shared",

    ":core:domain",
    ":core:database",
    ":core:crypto",
    ":core:security",
    ":core:designsystem",
    ":core:navigation",
    ":core:otp",
    ":core:interchange",
    ":core:passkeys",
    ":core:sync",
    ":core:testing",

    ":feature:onboarding",
    ":feature:unlock",
    ":feature:vault",
    ":feature:credential",
    ":feature:generator",
    ":feature:health",
    ":feature:settings",
    ":feature:backup",
)
