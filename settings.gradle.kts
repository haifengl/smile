pluginManagement {
    val kotlinPluginVersion = extra["kotlinPluginVersion"] as String
    val dokkaPluginVersion = extra["dokkaPluginVersion"] as String
    repositories {
        mavenCentral()
        gradlePluginPortal()
        mavenLocal()
    }
    plugins {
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
// `serve` needs only base, core and deep; `chat` needs only base and deep.
// Docker image builds pass -PserveOnly or -PchatOnly so desktop modules (kotlin, studio, ...)
// are not configured and the Kotlin/Dokka plugins are not resolved.
if (providers.gradleProperty("chatOnly").isPresent) {
    include("base", "deep", "chat")
} else if (providers.gradleProperty("serveOnly").isPresent) {
    include("base", "core", "deep", "serve", "chat")
} else {
    include("base", "core", "deep", "nlp", "plot", "spark", "kotlin", "serve", "chat", "studio")
}
