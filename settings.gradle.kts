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

rootProject.name = "veridroid"
include(":core")

// Automatically include Android modules when Android SDK is available (or forced via -PincludeAndroid=true).
// This allows running pure-JVM `:core:test` in lightweight CI or sandbox environments without an Android SDK.
val sdkPath = providers.environmentVariable("ANDROID_HOME").orNull
    ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull
    ?: run {
        val localProps = file("local.properties")
        if (localProps.exists()) {
            localProps.readLines()
                .firstOrNull { it.trim().startsWith("sdk.dir=") }
                ?.substringAfter("=")
                ?.trim()
        } else null
    }

val includeAndroid = providers.gradleProperty("includeAndroid").orNull?.toBoolean()
    ?: (sdkPath != null && file("$sdkPath/platforms").isDirectory)

if (includeAndroid) {
    include(":app")
    include(":llama")
    include(":rebinding-test")
}
