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
    id("jacoco-report-aggregation")
}

val profiles = providers.systemProperty("quarkus.profile")
    .orElse(providers.gradleProperty("quarkus.profile"))
    .orElse(providers.environmentVariable("QUARKUS_PROFILE"))
    .getOrElse("prod")
    .split(",").map(String::trim).filter(String::isNotEmpty)

val nativeBuild = providers.systemProperty("quarkus.native.enabled")
    .orElse(providers.gradleProperty("quarkus.native.enabled"))
    .getOrElse("false") == "true"

// UI flavor: "infer" (micro/native — .sml/.onnx only), "jvm" (default — .sml/.onnx + stateless LLM chat),
// or "none" (GPU image — zero UI / zero Node.js / zero Quinoa).
val serveUi = providers.gradleProperty("serve.ui")
    .orElse(providers.systemProperty("serve.ui"))
    .getOrElse(if ("micro" in profiles || nativeBuild) "infer" else "jvm")
    .lowercase()

dependencies {
    implementation(project(":core"))
    implementation(project(":deep"))
    implementation(platform(libs.quarkus.bom))
    implementation("io.quarkus:quarkus-rest")
    implementation("io.quarkus:quarkus-rest-jackson")
    implementation("io.quarkus:quarkus-arc")
    implementation("io.quarkus:quarkus-smallrye-health")
    implementation("io.netty:netty-transport-native-epoll::linux-x86_64")
    implementation("io.netty:netty-transport-native-epoll::linux-aarch_64")
    implementation("org.jboss.slf4j:slf4j-jboss-logmanager:2.1.0.Final")
    if (serveUi != "none") {
        implementation(libs.quarkus.quinoa)
    }
    // Optional inference-plane plugins dropped into serve/plugins/ (default: include all; pass -Pserve.plugins=false to skip).
    if (providers.gradleProperty("serve.plugins").getOrElse("true") != "false") {
        implementation(fileTree("plugins") {
            include("**/*.jar")
        })
    }
    testImplementation("io.quarkus:quarkus-junit5")
    testImplementation(libs.bundles.rest.assured)

    // JaCoCo aggregated report
    jacocoAggregation(project(":base"))
    jacocoAggregation(project(":core"))
    jacocoAggregation(project(":deep"))
}

if (serveUi == "infer") {
    tasks.processResources {
        inputs.property("serve.ui", serveUi)
        filesMatching("application.properties") {
            filter { line ->
                line.replace("apps/serve-jvm/dist", "apps/serve-infer/dist")
                    .replace("run build:serve-jvm", "run build:serve-infer")
                    .replace("run dev:serve-jvm", "run dev:serve-infer")
            }
        }
    }
}

tasks.withType<Test> {
    systemProperty("java.util.logging.manager", "org.jboss.logmanager.LogManager")
    systemProperty("quarkus.test.flat-class-path", "true")
}

tasks.quarkusDev {
    workingDirectory = rootProject.layout.projectDirectory.asFile
    val reloadablePlugins = layout.projectDirectory.dir("plugins").asFileTree
        .matching { include("smile-*.jar") }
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
        add("--enable-native-access")
        add("ALL-UNNAMED")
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

tasks.register<Sync>("copyServeToStudio") {
    dependsOn(tasks.quarkusBuild)
    from(layout.buildDirectory.dir("quarkus-app"))
    into("$rootDir/studio/src/universal/serve")
}

tasks.build { finalizedBy("copyServeToStudio") }
