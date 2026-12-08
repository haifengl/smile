pluginManagement {
    val quarkusPluginVersion = extra["quarkusPluginVersion"] as String
    val quarkusPluginId = extra["quarkusPluginId"] as String
    val kotlinPluginVersion = extra["kotlinPluginVersion"] as String
    val dokkaPluginVersion = extra["dokkaPluginVersion"] as String
    repositories {
        mavenCentral()
        gradlePluginPortal()
        mavenLocal()
    }
    plugins {
        id(quarkusPluginId) version quarkusPluginVersion apply false
        // Resolved only when the :kotlin module is configured.
        id("org.jetbrains.kotlin.jvm") version kotlinPluginVersion apply false
        id("org.jetbrains.dokka") version dokkaPluginVersion apply false
    }
}

plugins {
    // Apply the foojay-resolver plugin to allow automatic download of JDKs
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "smile"
// `serve` needs only base, core and deep. The Docker image build passes -PserveOnly so that the desktop modules
// (kotlin, studio, ...) are not configured; the Kotlin and Dokka plugins are applied by :kotlin alone, so they are
// not resolved either.
if (providers.gradleProperty("serveOnly").isPresent) {
    include("base", "core", "deep", "serve")
} else {
    include("base", "core", "deep", "nlp", "plot", "spark", "kotlin", "serve", "studio")
}
