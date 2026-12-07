// A self-contained gRPC client for Releval's TrackQuery RPC, shaded into private packages.
// OpenSearch 2 and 3 ship their own (and different) gRPC, protobuf and Guava versions, so the plugin bundles
// this client as a single relocated JAR whose public API uses only JDK types.

plugins {
    `java-library`
    alias(libs.plugins.protobuf)
    // The version comes from the OpenSearch build-tools on the build's classpath.
    id("com.gradleup.shadow")
}

apply(from = "../gradle/errorprone.gradle.kts")

group = "co.releval"
version = rootProject.version
// Both OpenSearch builds include this project, so keep their outputs apart.
layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("grpc"))

repositories {
    mavenCentral()
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    implementation(libs.grpc.okhttp)
    implementation(libs.grpc.protobuf)
    implementation(libs.grpc.stub)
    implementation(libs.protobuf.java)
    compileOnly(libs.jspecify)
    testCompileOnly(libs.jspecify)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testImplementation(libs.grpc.netty.shaded)
    testRuntimeOnly(libs.junit.platform.launcher)
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
    }
    plugins {
        create("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}"
        }
    }
    generateProtoTasks {
        all().configureEach {
            plugins {
                create("grpc") {
                    option("@generated=omit")
                }
            }
        }
    }
}

tasks.shadowJar {
    archiveBaseName = "releval-grpc"
    listOf(
        "io.grpc",
        "io.perfmark",
        "com.google",
        "okio",
        "kotlin",
        "org.jetbrains",
        "org.intellij",
        "org.checkerframework",
        "javax.annotation",
        "org.codehaus.mojo",
    ).forEach { relocate(it, "co.releval.internal.$it") }
    mergeServiceFiles()
    filesMatching(listOf("META-INF/services/**", "META-INF/*.kotlin_module")) {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    exclude("META-INF/versions/**/module-info.class", "module-info.class")
}

// The plugin depends on this configuration, so it receives only the shaded JAR.
val bundled = configurations.create("bundled") {
    isCanBeConsumed = true
    isCanBeResolved = false
}
artifacts {
    add(bundled.name, tasks.shadowJar)
}

tasks.test {
    useJUnitPlatform()
}

// The client is internal to the plugin, so its Javadoc needn't tag every parameter. Generated code is left out.
tasks.javadoc {
    exclude("user_behavior_insights/**")
    (options as StandardJavadocDocletOptions).addBooleanOption("Xdoclint:all,-missing", true)
}
