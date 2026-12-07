// Installs the plugin ZIP in the official OpenSearch Docker image, next to a real Releval deployment, and checks
// through Releval's own API that captured searches arrive. Needs Docker, so it runs with `integrationTest`
// rather than `check`. It is a plain Java project, outside OpenSearch's build conventions, and tests the plugin
// only through OpenSearch's REST API.

plugins {
    `java-base`
}

// Both OpenSearch builds include this project, so keep their outputs apart.
layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("integration-tests"))

repositories {
    mavenCentral()
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

val test = sourceSets.create("test")

apply(from = "../gradle/errorprone.gradle.kts")

val pluginZip = configurations.create("pluginZip") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    "testCompileOnly"(libs.jspecify)
    "testImplementation"(libs.junit.jupiter)
    "testImplementation"(libs.assertj)
    "testImplementation"(libs.awaitility)
    "testImplementation"(libs.testcontainers)
    "testImplementation"(libs.jackson.databind)
    "testImplementation"(libs.bouncycastle.pkix)
    "testRuntimeOnly"(libs.junit.platform.launcher)
    "testRuntimeOnly"(libs.slf4j.simple)
    pluginZip(project(path = ":", configuration = "pluginZip"))
}

val openSearchVersion = rootProject.extra["openSearchVersion"] as String

tasks.register<Test>("integrationTest") {
    description = "Runs the integration tests against OpenSearch $openSearchVersion and Releval in Docker"
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = test.output.classesDirs
    classpath = test.runtimeClasspath
    useJUnitPlatform()

    inputs.files(pluginZip)
    jvmArgumentProviders.add { listOf("-Dtests.plugin.zip=${pluginZip.singleFile.absolutePath}") }
    systemProperty("tests.opensearch.version", openSearchVersion)
    // Test another Releval release, or a local build, with -PrelevalImage=<image>
    systemProperty("tests.releval.image", providers.gradleProperty("relevalImage").getOrElse("releval/releval:1.5.0"))
    systemProperty("tests.logs.dir", layout.buildDirectory.dir("logs").get().asFile.absolutePath)

    // Containers are external state, so every invocation starts a fresh deployment.
    outputs.upToDateWhen { false }
}
