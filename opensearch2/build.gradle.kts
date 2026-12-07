// Builds the plugin for OpenSearch 2. Keep both version strings in sync.
buildscript {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath("org.opensearch.gradle:build-tools:2.19.8")
        classpath(libs.errorprone.gradle.plugin)
    }
}

extra["openSearchVersion"] = "2.19.8"
apply(from = "../gradle/plugin.gradle.kts")
