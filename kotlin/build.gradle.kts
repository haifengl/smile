import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    id("buildlogic.common-conventions")
    kotlin("jvm")
    // Generates HTML documentation
    id("org.jetbrains.dokka")
    id("buildlogic.maven-publish-conventions")
}

// Compile bytecode to Java 25
tasks.withType<KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        freeCompilerArgs.add("-opt-in=kotlin.RequiresOptIn")
    }
}

// JUnit5
tasks.getByName<Test>("test") {
    useJUnitPlatform()
}

dependencies {
    implementation(kotlin("stdlib"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    api(project(":core"))
    api(project(":nlp"))
    api(project(":plot"))

    // The Kotlin scripting host API used by smile.studio.kernel.ScriptRunnerBridge.
    // It is only needed by hosts that embed the Kotlin scripting engine (Studio),
    // not by consumers of the smile-kotlin API, so it is kept off the published
    // POM (compileOnly). A host must put the same artifacts on its runtime
    // classpath.
    compileOnly(libs.kotlin.scripting.jvm.host)
    compileOnly(libs.kotlin.scripting.common)
    compileOnly(libs.kotlin.scripting.jvm)
    compileOnly(libs.kotlin.compiler.embeddable)
}

// ReadTest exercises the optional file formats of smile-base (Arrow/Parquet, Avro, SAS), which base declares
// compile-only; a consumer that reads those formats provides the libraries itself.
dependencies {
    testRuntimeOnly(libs.bundles.arrow)
    testRuntimeOnly(libs.parso) // SAS7BDAT
    testRuntimeOnly(libs.avro) { exclude("org.slf4j", "slf4j-log4j12") }
    testRuntimeOnly(libs.snappy) // for avro
}

// The Kotlin scripting host API is not needed at test time either, as the
// Kotlin module tests exercise the SMILE API rather than the scripting bridge.

// Sets test working directory to parent (root) directory
tasks.withType<Test> {
    workingDir = rootProject.projectDir
}

// Configure existing Dokka task to output HTML
dokka {
    pluginsConfiguration.html {
        footerMessage.set("Copyright © 2010-2026 Haifeng Li. All rights reserved. Use is subject to license terms.")
    }
    moduleName.set("smile-kotlin")
    dokkaSourceSets.main {
        includes.from("packages.md")
        sourceLink {
            localDirectory.set(file("src/main/kotlin"))
            remoteUrl("https://github.com/haifengl/smile/tree/master/kotlin/src/main/kotlin")
            remoteLineSuffix.set("#L")
        }
    }
    dokkaPublications.html {
        outputDirectory.set(layout.buildDirectory.dir("../../target/docs/kotlin"))
    }
}
