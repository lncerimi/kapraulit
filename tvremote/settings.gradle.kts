pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    // Versions live here rather than in a root build file, so the Android plugin is only
    // resolved when :app is included.
    plugins {
        id("com.android.application") version "8.7.3"
        id("org.jetbrains.kotlin.android") version "2.0.21"
        id("org.jetbrains.kotlin.jvm") version "2.0.21"
        id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
        id("com.google.protobuf") version "0.9.4"
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "TvRemote"
include(":protocol")
// The protocol module is plain Kotlin/JVM and builds without the Android SDK.
// `gradle -PprotocolOnly :protocol:test` skips the app where no SDK is installed.
if (!providers.gradleProperty("protocolOnly").isPresent) {
    include(":app")
}
