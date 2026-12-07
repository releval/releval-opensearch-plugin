# Contributing

Thanks for helping to improve the Releval plugin for OpenSearch.
This guide explains how the project is organized, how to build and test it, and how changes are released.

Report bugs and suggest features in [GitHub issues](https://github.com/releval/releval-opensearch-plugin/issues).
For anything substantial, open an issue to discuss it before you start on a pull request.

## Prerequisites

- **JDK 21** to build the OpenSearch 2 plugin, and **JDK 25** to build the OpenSearch 3 plugin.
  [Eclipse Temurin](https://adoptium.net) matches the JDKs that OpenSearch bundles.
- **Docker** for the integration tests.
  [Testcontainers](https://java.testcontainers.org/supported_docker_environment/) supports Docker Desktop, Docker Engine and compatible runtimes.

Each build has its own Gradle wrapper, which downloads the right Gradle version.

## Project layout

| Path | Contents |
| --- | --- |
| `src/main/java` | The plugin's code, shared by both OpenSearch versions. |
| `src/test/java` | Unit tests, which run against both OpenSearch versions. |
| `opensearch2/`, `opensearch3/` | A Gradle build for each OpenSearch line, with the code and security policy that differ between them. |
| `grpc/` | The gRPC client and Releval's protobuf contract, shaded into one JAR. |
| `integration-tests/` | Testcontainers tests that run the plugin ZIP in OpenSearch's Docker image against a real Releval. |
| `gradle/` | Build logic and dependency versions that both builds share. |

### Why two builds?

The plugin uses OpenSearch's own Gradle plugin, `opensearch.opensearchplugin`, to package the ZIP and run OpenSearch's checks.
Each OpenSearch line's Gradle plugin needs a different Gradle version, so each line has its own build.
Both builds compile the shared sources in `src`, together with their own adapters:

- `RelevalPlugin` extends the shared `AbstractRelevalPlugin`, and listens for updates to the dynamic settings in `createComponents`, whose `Client` parameter moved package in OpenSearch 3.
- `RelevalActionFilter` adapts the shared `CaptureFilter` to the `ActionFilter` interface, whose signature changed in OpenSearch 3.
- `Privileged` runs network calls with the plugin's own permissions. OpenSearch 2 enforces those with the Java security manager, and OpenSearch 3 with its own agent.
- `plugin-security.policy` lists the permissions each version needs.

Both ZIPs target Java 21, which both OpenSearch lines support.

### How a capture flows through the code

1. `AbstractRelevalPlugin` registers the `ext.releval` search extension, `RelevalExtension`, and, on nodes with `releval.url`, the action filter.
2. `CaptureFilter` sees each search, and follows the dynamic `releval.enabled` and `releval.capture_query_body` settings. While capture is enabled, it validates a marked search's extension into a `QueryCapture`, lets the search run, and adds the correlation IDs to the response.
3. The configured `RelevalClient` builds its request for the capture and its result IDs: `HttpJsonRelevalClient` writes the JSON body, and `GrpcRelevalClient` builds the protobuf `TrackQueryRequest` with `TrackQuery`.
4. `CaptureSender` queues the request, within limits on its encoded size, and sends it on its own threads. Both clients get access tokens from `OAuthTokenProvider`.

## Building and testing

Run each build from its directory, with `JAVA_HOME` set to the JDK it needs.
On Windows, use `gradlew.bat` in place of `./gradlew`.

```sh
cd opensearch2                  # JDK 21; or opensearch3, with JDK 25
./gradlew check                 # Formatting, static analysis, OpenSearch's checks, and unit tests
./gradlew bundlePlugin          # Builds build/distributions/releval-<version>-opensearch-<version>.zip
./gradlew integrationTest       # Integration tests, with Docker
```

Changes to shared code must pass in both builds.
Pull requests run both automatically.

### Formatting

Java code is formatted with [Palantir Java Format](https://github.com/palantir/palantir-java-format) through Spotless, and `check` fails if anything is unformatted.
Before you commit, format the code from either build:

```sh
./gradlew spotlessApply
```

### Static analysis

Every Java project compiles with [Error Prone](https://errorprone.info) and [NullAway](https://github.com/uber/NullAway), and with all of javac's lint warnings.
Any warning fails the build.
Fix what they report, and suppress a finding only where it is wrong, with a comment that explains why.

NullAway checks every package marked `@NullMarked` in its `package-info.java`, which all of the project's packages are.
In those packages, fields, parameters and return values are non-null unless they are annotated with JSpecify's `@Nullable`.
A new package needs its own `package-info.java` with `@NullMarked`.

The configuration is in `gradle/errorprone.gradle.kts`.

### Unit tests

Unit tests use JUnit and AssertJ, and run on the same JDK as the OpenSearch version they test.
They cover parsing and validating `ext.releval`, building captures and their JSON and protobuf requests, the action filter, the delivery queue, and the HTTP, OAuth and gRPC clients against in-process servers.

### Integration tests

The integration tests start Postgres, ClickHouse and Releval, then OpenSearch nodes with the plugin installed, and check through Releval's own API that captured searches arrive intact.
They cover:

- `CaptureIT`: what a node captures, and what it doesn't, including multi-search, invalid requests and a Releval that has stopped responding.
- `TransportIT`: each transport, HTTP and gRPC, with and without TLS.
- `SecuredClusterIT`: a two-node cluster with the Security plugin, where nodes share an App Client, one delivers over HTTP and the other over gRPC, and searches come from a user who can only search.

Each run starts fresh containers and removes them afterwards.
Container logs are saved in `build/integration-tests/logs`, and test reports in `build/integration-tests/reports`.

The tests use Releval 1.5.0 by default.
To test another release, or a Releval image you built yourself:

```sh
./gradlew integrationTest -PrelevalImage=releval/releval:1.6.0
```

To run a single test class, add `--tests '*CaptureIT'`.

## Changing the code

- Put code that works with both OpenSearch versions in `src`, and only what can't be shared in `opensearch2` or `opensearch3`.
- Keep the plugin's dependencies to a minimum. Its ZIP may not contain classes that OpenSearch already has, which `jarHell` checks.
- Add tests for new behavior, and an integration test when it depends on OpenSearch or Releval.
- Document new or changed settings and behavior in the README.

### Supporting a new OpenSearch version

1. Update the OpenSearch version in `opensearchN/build.gradle.kts`. Both the build-tools dependency and `openSearchVersion` must match.
2. If OpenSearch's Gradle plugin needs a newer Gradle, update the wrapper with `./gradlew wrapper --gradle-version <version>`.
3. Run `check` and `integrationTest`, and fix any API changes in `src` or the version's adapters.
4. Update the compatibility table in the README.

A new major OpenSearch version needs a new build directory, with its own adapters and `src/main/plugin-metadata/plugin-security.policy`, and a job in the CI workflow.

### Updating Releval's protobuf contract

`grpc/src/main/proto` holds unmodified copies of Releval's published contract, from version 1.5.0 of [Releval's gRPC API](https://releval.co/docs/api-concepts/grpc-api/).
The build generates the Java messages and stubs from them.

To update the contract, replace both `.proto` files with those of a newer Releval release, note the version in this section, and run both builds' tests.
To capture a new field, add it to `QueryCapture` and to the JSON that `HttpJsonRelevalClient` writes, then add a setter for it to `TrackQuery`'s builder, and call it in `GrpcRelevalClient`.

The `grpc` project shades gRPC, protobuf, Guava, OkHttp and their dependencies into private packages, because OpenSearch 2 and 3 each ship different versions of some of them.
Its public API, `TrackQuery` and `GrpcQueryClient`, uses only JDK types, so the plugin never depends on the shaded classes.

## Releasing

Releases are published from tags.
Push a tag such as `v1.2.3`, or `v1.2.3-rc.1` for a prerelease, and the release workflow:

1. Builds and tests the plugin for every OpenSearch version, with the tag's version.
2. Publishes a GitHub release with each ZIP and its SHA-512 checksum, and notes generated from the merged pull requests.

```sh
git tag v1.2.3
git push origin v1.2.3
```

## License

By contributing, you agree that your contributions are licensed under the [Apache License, Version 2.0](LICENSE).
