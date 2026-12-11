buildscript {
    configurations.classpath {
        resolutionStrategy.eachDependency {
            // The Quarkus Gradle plugin pulls plexus-utils 4.0.2, which has vulnerabilities.
            if (requested.group == "org.codehaus.plexus" && requested.name == "plexus-utils") {
                useVersion("4.0.3")
            }
        }
    }
}

plugins {
    id("buildlogic.java-common-conventions")
    alias(libs.plugins.quarkus)
}

dependencies {
    implementation(project(":deep"))
    implementation(platform(libs.quarkus.bom))
    implementation("io.quarkus:quarkus-rest")
    implementation("io.quarkus:quarkus-rest-jackson")
    implementation("io.quarkus:quarkus-arc")
    implementation("io.quarkus:quarkus-smallrye-health")
    implementation("io.netty:netty-transport-native-epoll::linux-x86_64")
    implementation("io.netty:netty-transport-native-epoll::linux-aarch_64")
    implementation("org.jboss.slf4j:slf4j-jboss-logmanager:2.1.0.Final")
    implementation("io.quarkus:quarkus-hibernate-orm-panache")
    implementation("io.quarkus:quarkus-jdbc-h2")
    implementation("io.quarkus:quarkus-jdbc-postgresql")
    implementation(libs.quarkus.quinoa)
    // Optional plugins dropped into chat/plugins/ (default: include all; pass -Pchat.plugins=false to skip).
    if (providers.gradleProperty("chat.plugins").getOrElse("true") != "false") {
        implementation(fileTree("plugins") {
            include("**/*.jar")
        })
    }
    testImplementation("io.quarkus:quarkus-junit5")
    testImplementation("io.quarkus:quarkus-test-h2")
    testImplementation(libs.bundles.rest.assured)
}

tasks.withType<Test> {
    systemProperty("java.util.logging.manager", "org.jboss.logmanager.LogManager")
    systemProperty("quarkus.test.flat-class-path", "true")
}

tasks.quarkusDev {
    workingDirectory = rootProject.layout.projectDirectory.asFile
    val reloadablePlugins = layout.projectDirectory.dir("plugins").asFileTree
        .matching { include("smile-*.jar", "**/ioa-*.jar") }
        .files
        .joinToString(",") {
            val group = io.quarkus.runtime.util.HashUtil.sha1(it.parentFile.absolutePath)
            "${group}:${it.nameWithoutExtension}"
        }
    jvmArgs = buildList {
        add("--add-opens")
        add("java.base/java.lang=ALL-UNNAMED")
        add("--add-opens")
        add("java.base/java.nio=ALL-UNNAMED")
        if (reloadablePlugins.isNotEmpty()) {
            add("-Dquarkus.class-loading.reloadable-artifacts=${reloadablePlugins}")
        }
    }
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-parameters")
}

tasks.withType<Javadoc> {
    enabled = false
}

tasks.register<Sync>("copyChatToStudio") {
    dependsOn(tasks.quarkusBuild)
    from(layout.buildDirectory.dir("quarkus-app"))
    into("$rootDir/studio/src/universal/chat")
}

tasks.build { finalizedBy("copyChatToStudio") }
