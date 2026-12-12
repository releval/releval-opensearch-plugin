# Releval plugin for OpenSearch

[![CI](https://github.com/releval/releval-opensearch-plugin/actions/workflows/ci.yml/badge.svg)](https://github.com/releval/releval-opensearch-plugin/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

Capture OpenSearch searches, and the IDs of their results in order, in [Releval](https://releval.co)'s [User Behavior Insights](https://releval.co/docs/user-behavior-insights).

Add `ext.releval` to a search and the plugin records the query in Releval, then returns IDs that link it to what the user does next.
Your application doesn't need to call Releval's [Track Query API](https://releval.co/docs/user-behavior-insights/track-queries) itself, and it gets the results it always did.

- **Opt-in per search**: only searches that carry `ext.releval` are captured.
- **Never in the way of a search**: delivery happens in the background, on a bounded queue, so Releval's latency or availability never slows or fails a search.
- **HTTP or gRPC**: deliver captures as JSON over HTTP, or as protobuf over gRPC.
- **Secure by default**: OAuth 2.0 App Client credentials live in the OpenSearch keystore, and TLS certificates and hostnames are always verified.

The plugin follows the search extension and action filter design of OpenSearch's [User Behavior Insights plugin](https://github.com/opensearch-project/user-behavior-insights), but sends queries to Releval rather than to an OpenSearch index.

## How it works

```mermaid
sequenceDiagram
    autonumber
    actor User as User's browser
    participant App as Your application
    participant OpenSearch as OpenSearch with the plugin
    participant Releval

    User->>App: Searches
    App->>OpenSearch: Search with ext.releval
    OpenSearch-->>App: Results, with query_id and query_response_id
    App-->>User: Results
    OpenSearch-)Releval: Query and ordered result IDs, in the background
    User->>Releval: Clicks and other events, with the same IDs
```

1. Your application adds `ext.releval` to a search, with at least the query as the user typed it.
2. OpenSearch runs the search as usual.
3. The plugin adds `ext.releval.query_id` and `ext.releval.query_response_id` to the response.
4. Your application returns the results, and passes the IDs on to the browser.
5. The plugin queues the query and the IDs of its results, in order, and a background worker sends them to Releval.
6. The browser sends click and other events to Releval with the same IDs, for example with Releval's [browser tracker](https://releval.co/docs/user-behavior-insights/browser-tracker).

## Compatibility

Each release has a ZIP for each supported OpenSearch version.
OpenSearch only installs a plugin built for its exact version, so use the ZIP that matches your cluster.

| OpenSearch | Plugin ZIP |
| --- | --- |
| 2.19.8 | `releval-<version>-opensearch-2.19.8.zip` |
| 3.10.1 | `releval-<version>-opensearch-3.10.1.zip` |

The plugin **needs Releval 1.5.0 or later, with User Behavior Insights enabled.**

## Installation

### 1. Create an App Client in Releval

User Behavior Insights needs Releval to be [configured with ClickHouse](https://releval.co/docs/configuration/data-storage#clickhouse).
[Create an App Client](https://releval.co/docs/app-clients) with the **Member** role, and note its client ID and secret.
Every OpenSearch node can share the same App Client.

### 2. Install the plugin on every node

On each node, install the ZIP from the [latest release](https://github.com/releval/releval-opensearch-plugin/releases/latest):

```sh
bin/opensearch-plugin install https://github.com/releval/releval-opensearch-plugin/releases/download/v<version>/releval-<version>-opensearch-3.10.1.zip
```

The installer asks you to grant the plugin permission to connect to the network, which it needs to reach Releval.
Each release also publishes a `.sha512` checksum for each ZIP.

Add the App Client's credentials to the keystore.
Each command prompts for the value, so it never appears in a configuration file or your shell history.

```sh
bin/opensearch-keystore add releval.oauth.client_id
bin/opensearch-keystore add releval.oauth.client_secret
```

### 3. Connect each node to Releval

Add Releval's URL to `opensearch.yml`, then restart the node:

```yaml
releval.url: https://releval.example.com/
```

A node with `releval.url` won't start without a valid URL and both keystore credentials, but it doesn't contact Releval until it captures a search.

### 4. Turn on capture

Once every node is connected, turn on capture for the whole cluster:

```sh
curl -X PUT "localhost:9200/_cluster/settings" -H 'Content-Type: application/json' \
  -d '{"persistent": {"releval.enabled": true}}'
```

Set `releval.enabled` to `false` the same way to pause capture, for example while Releval is being maintained.

## Configuration

### Cluster settings

These settings decide what the cluster captures.
They are dynamic, so set them for the whole cluster with the [cluster settings API](https://docs.opensearch.org/latest/api-reference/cluster-api/cluster-settings/), and they take effect immediately.
A value in `opensearch.yml` applies to that node until a cluster setting overrides it.

| Setting | Default | Description |
| --- | --- | --- |
| `releval.enabled` | `false` | Captures marked searches when `true`. Nodes without `releval.url` never capture. |
| `releval.capture_query_body` | `true` | Records the search body in the `query` query attribute. |

### Node settings

These settings decide how each node reaches Releval, and the resources it uses for delivery.
They go in `opensearch.yml`, and changes need a restart.
To rotate credentials, update the keystore on each node and restart it.

| Setting | Default | Description |
| --- | --- | --- |
| `releval.url` | | Releval's base URL, which connects the node to Releval. It may include a path prefix, under which the plugin calls `oauth2/token` and `api/v1/ubi/track-query`. |
| `releval.transport` | `http` | How to deliver captures: `http` for JSON over HTTP, or `grpc` for protobuf over gRPC. |
| `releval.grpc.url` | `releval.url` | Releval's gRPC endpoint, when it differs from `releval.url`. It can't have a path prefix. |
| `releval.workers` | `2` | Threads delivering captures, from 1 to 32. |
| `releval.queue_size` | `1000` | Captures that can wait for delivery. |
| `releval.queue_bytes` | `16mb` | Total encoded size of waiting and in-flight captures. |
| `releval.max_record_bytes` | `1mb` | Largest encoded capture to deliver. Larger captures are dropped. |
| `releval.request_timeout` | `5s` | Time allowed for each request to Releval, from connecting to reading the response. |
| `releval.connect_timeout` | `releval.request_timeout` | Time allowed to connect to Releval over HTTP, including the TLS handshake. Set it lower to give up sooner on a Releval that can't be reached. |
| `releval.oauth.client_id` | | App Client ID. Keystore only. |
| `releval.oauth.client_secret` | | App Client secret. Keystore only. |

### Transports

HTTP is the default.
To send protobuf messages over gRPC instead:

```yaml
releval.transport: grpc
```

Tokens always come from `releval.url` over HTTP.
gRPC uses the same scheme, host and port unless Releval serves gRPC on another endpoint:

```yaml
releval.url: https://releval.example.com/tenant/
releval.transport: grpc
releval.grpc.url: https://grpc.releval.example.com:8443/
```

The gRPC endpoint must support HTTP/2 and serve `user_behavior_insights.v1.UserBehaviorInsightsService/TrackQuery` at its root.
`https` uses TLS, and `http` uses unencrypted HTTP/2, which is only suitable for a private network.
Both transports deliver the same data, and neither falls back to the other.
The queue limits count each capture's encoded size: its JSON body over HTTP, or its protobuf message over gRPC.
Protobuf is more compact, so the same `releval.queue_bytes` holds more captures over gRPC, although a queued message takes more memory than its encoded size.
Over gRPC, numbers in `query_attributes` are sent as floating-point values, because protobuf's `Struct` has no integer type, so integers larger than 2<sup>53</sup> lose precision.

### TLS

The plugin verifies Releval's certificate and hostname with the JVM's default truststore.
If Releval's certificate comes from a private CA, add a truststore that contains it to the node's JVM options.
`javax.net.ssl.trustStore` replaces the JVM's default CA certificates for the whole node, so include any others the node needs:

```text
-Djavax.net.ssl.trustStore=/usr/share/opensearch/config/releval-truststore.p12
-Djavax.net.ssl.trustStorePassword=<password>
```

The plugin never follows redirects, and it honours the JVM's standard proxy settings.

## Capturing a search

Add `ext.releval` to the body of a search:

```json
{
  "query": { "match": { "title": "winter coat" } },
  "ext": {
    "releval": {
      "user_query": "winter coat",
      "application": "catalog-search",
      "client_id": "browser-123",
      "query_attributes": { "experiment": "winter-ranking", "cohort": 2 }
    }
  }
}
```

The response has its usual shape, with the IDs that correlate later events with this query:

```json
{
  "hits": { "...": "..." },
  "ext": {
    "releval": {
      "query_id": "5b0f0c5e-1f7b-4a6e-9d43-2b3a7e1f6c10",
      "query_response_id": "c9e2a4f1-77d3-4b8e-8a5f-0e6d1b2c3a49"
    }
  }
}
```

Return these IDs to the browser, so that its events can refer to the query.
While capture is disabled, searches with `ext.releval` still run as usual, but their responses have no IDs.
They don't confirm that Releval received the capture.
`_msearch` works the same way, for each search in the request that carries `ext.releval`.

Each search names its own `application`, because one cluster often serves several, such as a catalog search and its type-ahead.
The plugin records a search's application only if it sends one.

### Fields

| Field | Description |
| --- | --- |
| `user_query` | Required. The query as the user entered it. It can't be blank. |
| `query_id` | ID of the user's query. Generated if absent or empty. Give related searches, such as further pages of results, the same `query_id`. |
| `query_response_id` | ID of this response. Generated if absent or empty. |
| `application` | Source of the query, such as `type-ahead` or `primary-search`. Recorded only if the search sends it. |
| `client_id` | ID of the browser, service or user that searched. |
| `object_id_field` | Field holding each result's ID, if not `_id`. See [result IDs](#result-ids). |
| `timestamp` | When the search happened, in ISO 8601 with an offset, such as `2026-01-02T03:04:05+02:00`. Defaults to the time OpenSearch received it. Stored in UTC. |
| `query_attributes` | Any other JSON object to record, such as an experiment or cohort. |

`query_id`, `application`, `client_id` and `object_id_field` are limited to 100 characters, as they are in Releval.
A search with an unknown field, a value of the wrong type or an invalid value fails with a `400` response.
Searches that fail for any other reason aren't captured.

### Result IDs

Result IDs are each hit's `_id`, in the order OpenSearch returned the hits.
To record a business ID instead, such as a SKU, set `object_id_field` to its field name, or a dotted path such as `product.sku`.
The plugin reads the field from the hit's returned `fields` first, then from its `_source`, so make sure the search returns it.
Numeric IDs are recorded as strings.
If any hit's ID is missing, empty, an object or has several values, the search still succeeds but isn't captured.

### Query body

By default, the plugin records the search body, without `ext.releval`, as a JSON string in the `query` query attribute, replacing any `query` attribute you supply.
Set the `releval.capture_query_body` cluster setting to `false` to record only the attributes you supply.

The plugin sends Releval only the fields above, the result IDs and, optionally, the search body.
It never sends document contents, scores or HTTP headers.

## Delivery and operations

Each node delivers its own captures, and obtains and caches its own access token, which it renews before it expires.
A search never waits for delivery.
The plugin prepares a capture when the search completes, which takes time proportional to the number of hits and the size of the query.

Captures are delivered at most once:

- **Rejected tokens**: if Releval rejects a token, the plugin requests a new one and tries the capture once more.
- **Other failures**: the capture is dropped, because Releval doesn't deduplicate queries and a retry could record one twice. After a failed token request, the plugin waits a second before requesting another.
- **Full queue**: when the queue, or its memory limit, is full, new captures are dropped rather than slowing searches.
- **Shutdown**: a stopping node allows five seconds to deliver queued captures, then drops the rest. Captures aren't kept on disk.

Every minute, each node logs how many captures it has queued, sent, failed to send and dropped, and the memory they hold.
Lost captures also cause a warning, at most once a minute, that contains no query data or credentials.
To log the cause of each failure, enable debug logging for the plugin, bearing in mind that causes can describe the captured search:

```sh
curl -X PUT "localhost:9200/_cluster/settings" -H 'Content-Type: application/json' \
  -d '{"persistent": {"logger.co.releval.opensearch": "debug"}}'
```

If captures fail, check that each node can reach `releval.url`, that the App Client exists and has the Member role, and that User Behavior Insights is enabled in Releval.

### Security

The plugin needs no OpenSearch permissions of its own, and doesn't write to OpenSearch.
It captures a search after the Security plugin has authorized it, so users only need their usual search permissions.
The App Client's credentials authorize every capture, whoever searched.

Scroll and asynchronous search continuations aren't captured.
Cross-cluster search isn't tested.

## Development

The plugin is built with Gradle, and has a build for each OpenSearch line in `opensearch2` and `opensearch3`.
Integration tests use [Testcontainers](https://testcontainers.com) to run the plugin in OpenSearch's official Docker image against a real Releval deployment.

```sh
cd opensearch3
./gradlew check bundlePlugin   # Unit tests and checks, then build the ZIP in build/distributions
./gradlew integrationTest      # Integration tests, with Docker
```

See [CONTRIBUTING.md](CONTRIBUTING.md) to set up a development environment, learn how the code is organized and contribute changes.

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for attributions.
