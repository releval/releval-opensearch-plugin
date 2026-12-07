plugins {
    alias(libs.plugins.spotless)
}

repositories {
    mavenCentral()
}

// Both builds format the same sources, but each keeps formatter state in its own build directory.
layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("formatting"))

spotless {
    java {
        target(
            "src/**/*.java",
            "opensearch2/src/**/*.java",
            "opensearch3/src/**/*.java",
            "grpc/src/**/*.java",
            "integration-tests/src/**/*.java",
        )
        palantirJavaFormat(libs.versions.palantir.java.format.get())
        endWithNewline()
    }
}
