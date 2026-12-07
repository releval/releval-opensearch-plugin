// Builds the plugin for OpenSearch 3. Keep both version strings in sync.
buildscript {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath("org.opensearch.gradle:build-tools:3.10.1")
        classpath(libs.errorprone.gradle.plugin)
    }
}

extra["openSearchVersion"] = "3.10.1"
apply(from = "../gradle/plugin.gradle.kts")
