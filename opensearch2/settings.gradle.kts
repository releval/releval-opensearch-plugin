rootProject.name = "releval-opensearch2"

dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

include(":formatting")
project(":formatting").projectDir = file("..")
project(":formatting").buildFileName = "gradle/format.gradle.kts"

include(":grpc")
project(":grpc").projectDir = file("../grpc")

include(":integration-tests")
project(":integration-tests").projectDir = file("../integration-tests")
