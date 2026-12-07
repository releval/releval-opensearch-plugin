import net.ltgt.gradle.errorprone.errorprone
import org.gradle.api.artifacts.VersionCatalogsExtension

// Static analysis for every Java project: Error Prone, and NullAway for packages annotated with JSpecify's
// @NullMarked. Every warning, from javac and Error Prone alike, fails the build.
// Projects provide JSpecify's annotations themselves: OpenSearch brings its own version to the plugin.

buildscript {
    dependencies {
        // Applied scripts need the build's plugin classes (the Error Prone plugin) on their own classpath.
        classpath(files(project.rootProject.buildscript.configurations.getByName("classpath")))
    }
}

apply(plugin = "net.ltgt.errorprone")

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

dependencies {
    add("errorprone", libs.findLibrary("errorprone-core").get())
    add("errorprone", libs.findLibrary("nullaway").get())
}

tasks.withType<JavaCompile>().configureEach {
    // "classfile" reports problems in dependencies' class files, such as Log4j's references to OSGi annotations.
    options.compilerArgs.addAll(listOf("-Xlint:all,-classfile", "-Werror"))
    options.errorprone {
        error("NullAway")
        option("NullAway:OnlyNullMarked", true)
        // Trust @Nullable annotations on the libraries the code calls, such as OpenSearch's.
        option("NullAway:AcknowledgeRestrictiveAnnotations", true)
        // Code generated from Releval's protobuf contract.
        excludedPaths = ".*/generated/.*"
    }
}
