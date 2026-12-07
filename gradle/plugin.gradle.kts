import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.Zip
import org.gradle.api.tasks.testing.Test
import org.opensearch.gradle.plugin.PluginPropertiesExtension

// Shared by the opensearch2 and opensearch3 builds, which set `openSearchVersion` before applying it.

buildscript {
    dependencies {
        // Applied scripts need the build's plugin classes (OpenSearch build-tools) on their own classpath.
        classpath(files(project.buildscript.configurations.getByName("classpath")))
    }
}

apply(plugin = "java")
apply(plugin = "opensearch.opensearchplugin")
apply(from = "../gradle/errorprone.gradle.kts")

val openSearchVersion = extra["openSearchVersion"] as String
val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

group = "co.releval"
// Release builds pass the version from the Git tag: -PpluginVersion=1.2.3
version = providers.gradleProperty("pluginVersion").getOrElse("0.0.0-SNAPSHOT")

repositories {
    mavenCentral()
}

configure<PluginPropertiesExtension> {
    name = "releval"
    description = "Captures searches and their ordered result IDs in Releval"
    classname = "co.releval.opensearch.RelevalPlugin"
    licenseFile = file("../LICENSE")
    noticeFile = file("../NOTICE")
}

// OpenSearch 2 and 3 both run on Java 21, so both plugin ZIPs target it.
configure<JavaPluginExtension> {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

// Version-independent code lives in ../src. Each build adds its own adapters from ./src.
configure<SourceSetContainer> {
    named("main") {
        java.srcDir("../src/main/java")
    }
    named("test") {
        java.srcDir("../src/test/java")
    }
}

// The shaded gRPC client is bundled in the plugin ZIP, so it is on the classpaths but not a published dependency.
val grpcClient = configurations.create("grpcClient") {
    isCanBeConsumed = false
    isCanBeResolved = false
}
listOf("compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath").forEach {
    configurations.named(it) {
        extendsFrom(grpcClient)
    }
}

dependencies {
    add(grpcClient.name, project(":grpc", "bundled"))
    add("testImplementation", libs.findLibrary("junit-jupiter").get())
    add("testImplementation", libs.findLibrary("assertj").get())
    add("testRuntimeOnly", libs.findLibrary("junit-platform-launcher").get())
}

// OpenSearch's build fails every configuration with conflicting versions, which Error Prone's own dependencies
// have, so the compiler loads Error Prone from a detached configuration that the rule doesn't reach.
val errorproneProcessorPath =
    configurations.detachedConfiguration(*configurations.getByName("errorprone").dependencies.toTypedArray())
tasks.withType<JavaCompile>().configureEach {
    options.annotationProcessorPath = errorproneProcessorPath
}

// OpenSearch's build makes testImplementation dependencies non-transitive and fails on version conflicts.
// JUnit and AssertJ need their dependencies, except those OpenSearch already provides at its own versions.
configurations.named("testImplementation") {
    dependencies.configureEach {
        if (this is ModuleDependency && group in setOf("org.junit.jupiter", "org.assertj")) {
            isTransitive = true
            exclude(group = "net.bytebuddy")
            exclude(group = "org.jspecify")
        }
    }
}

val bundlePlugin = tasks.named<Zip>("bundlePlugin") {
    archiveFileName = "releval-${project.version}-opensearch-$openSearchVersion.zip"
}

// Shares the ZIP with the integration-tests project.
val pluginZip = configurations.create("pluginZip") {
    isCanBeConsumed = true
    isCanBeResolved = false
}
artifacts {
    add(pluginZip.name, bundlePlugin)
}

tasks.named<Test>("test") {
    useJUnitPlatform()
    include("**/*Tests.class")
}

tasks.named("check") {
    dependsOn(":formatting:spotlessCheck", ":grpc:check")
}

// The tests use JUnit Jupiter rather than OpenSearch's randomized test framework, whose conventions this checks.
tasks.named("testingConventions") {
    enabled = false
}
// OpenSearch doesn't publish the logger-usage checker this task runs.
tasks.named("loggerUsageCheck") {
    enabled = false
}
// The plugin is distributed as a ZIP from GitHub releases, not published to Maven.
tasks.named("validateNebulaPom") {
    enabled = false
}
// The shaded gRPC client's optional dependencies (Android, Conscrypt and others) are deliberately absent.
tasks.named("thirdPartyAudit") {
    enabled = false
}
