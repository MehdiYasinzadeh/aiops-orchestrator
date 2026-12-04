# aiops-orchestrator

Core of an on-premise AIOps platform: ingests application logs, separates real failures from noise, and (roadmap) asks a **local** LLM for a root cause and a fix. No data leaves your network.

> Persian version: [README.md](README.md) · Design docs: [`docs/`](docs) (PRD, SDD, API specs, security, ADRs)

**Stack:** Java 25 · Spring Boot 4.2 · PostgreSQL + Liquibase · Kafka · Grafana Loki · gRPC/Protobuf

## Status

| Capability | State |
|---|---|
| OTLP/HTTP log intake (`/v1/logs`, Protobuf + JSON, gzip) | ✅ done, tested end to end |
| Kafka log intake (plain text, JSON, Spring Boot ECS) | ✅ done, tested end to end |
| Smart labels + micro-batched push to Loki | ✅ done |
| API-key protection, Prometheus metrics | ✅ done |
| Rolling per-service context buffer, error-signature extractor | ✅ done |
| Layer-1 detector client (`aiops-laya-detector`, gRPC) with deadline, circuit breaker and rule fallback | ✅ done, tested end to end |
| Incident recording (de-duplicated per service + signature, atomic counter) | ✅ done, tested end to end |
| Layer-2 root-cause analysis with a local LLM (Spring AI + Ollama, English, up to 3 turns with `NEED_MORE_LOGS`) | ✅ done, tested end to end on a real Ollama server |
| RCA input quality: stack-trace compaction, key facts, isolation of unrelated errors, opt-in quality benchmark | ✅ done (benchmark 6/8 → 8/8 on `qwen2.5-coder:7b`, see below) |
| Grafana incident dashboard | ✅ done (`aiops-observability`) |
| Secret/PII masking before logs reach the LLM, English → Persian analysis output, model comparison | ⏳ planned |

## Related repositories

| Repo | Role |
|---|---|
| `aiops-orchestrator` | this repo, the orchestration core |
| `aiops-observability` | Docker Compose: PostgreSQL, Kafka, Loki, Grafana |
| `aiops-demo-client` | demo Spring Boot app that emits normal logs and real errors via OTLP |
| `aiops-laya-detector` | fast layer-1 gRPC classifier (NORMAL vs ERROR) |

## Quick start

Requirements: JDK 25, Docker.

```bash
# 1. Infrastructure (Postgres :5432, Kafka :9092, Loki :3100, Grafana :3000)
cd ../aiops-observability && docker compose up -d

# 1b. Layer-1 detector (:50051), see ../aiops-laya-detector/README.md. Optional: without it a local rule filter is used.

# 2. Orchestrator (:8080). Liquibase creates the schema on first start.
cd ../aiops-orchestrator
AIOPS_API_KEY=change-me ./mvnw spring-boot:run

# 3. Demo client (:8081): sends logs to the orchestrator
cd ../aiops-demo-client
MANAGEMENT_OPENTELEMETRY_LOGGING_EXPORT_OTLP_HEADERS_AUTHORIZATION="Bearer change-me" ./mvnw spring-boot:run
curl -X POST localhost:8081/api/simulate-burst
```

Then open Grafana at http://localhost:3000 (default `admin`/`admin`), go to **Explore → Loki** and query `{service="api-transmitter-demo"}`.

Send logs yourself:

```bash
curl -X POST localhost:8080/v1/logs \
  -H 'Content-Type: application/json' -H 'Authorization: Bearer change-me' \
  -d '{"resourceLogs":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"my-svc"}}]},"scopeLogs":[{"logRecords":[{"severityText":"ERROR","body":{"stringValue":"boom"}}]}]}]}'
```

Any OpenTelemetry SDK or Collector works: point its OTLP/HTTP logs exporter at `http://<host>:8080/v1/logs` (Protobuf or JSON, gzip allowed) and set the header `Authorization: Bearer <key>`.

## Configuration

All settings are in [`application.yml`](src/main/resources/application.yml) and can be overridden by environment variables.

| Variable | Default | Purpose |
|---|---|---|
| `AIOPS_API_KEY` | *(empty = auth disabled, dev only)* | Shared secret for `/v1/**` and `/actuator/**` (health stays open). Send as `Authorization: Bearer` or `X-API-Key` |
| `SPRING_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | local `aiops_db` | PostgreSQL |
| `KAFKA_BOOTSTRAP_SERVERS`, `AIOPS_KAFKA_ENABLED`, `AIOPS_KAFKA_TOPIC` | `localhost:9092`, `true`, `aiops.logs.raw` | Kafka intake |
| `AIOPS_LOKI_URL`, `AIOPS_LOKI_ENABLED` | `http://localhost:3100`, `true` | Loki target |
| `AIOPS_LOKI_BATCH_SIZE`, `AIOPS_LOKI_FLUSH_INTERVAL_MS` | `100`, `1000` | Micro-batching |
| `AIOPS_OTLP_MAX_BODY_BYTES` | `10485760` | Max decompressed OTLP body |
| `AIOPS_DEBOUNCE_WINDOW_SECONDS`, `AIOPS_DEBOUNCE_MAX_SIZE` | `60`, `50000` | Error de-duplication window |
| `AIOPS_DETECTOR_HOST` / `_PORT` / `_ENABLED` / `_TIMEOUT_MS` | `localhost` / `50051` / `true` / `500` | Layer-1 detector. If it is down or slow, a local rule filter takes over |
| `AIOPS_ANALYSIS_WINDOW_SIZE`, `AIOPS_ANALYSIS_FLUSH_INTERVAL_MS` | `20`, `500` | Events per window sent to the detector, and max wait for partial windows |
| `AIOPS_BUFFER_LINES_PER_SERVICE` | `500` | Context lines kept in memory per service |
| `AIOPS_LLM_BASE_URL`, `AIOPS_LLM_MODEL`, `AIOPS_LLM_NUM_CTX`, `AIOPS_LLM_ENABLED` | `http://localhost:11434`, `qwen2.5-coder:7b`, `8192`, `true` | Local LLM (Ollama). Analysis runs one incident at a time; answers are English, JSON-constrained |

OTLP error contract: `400` malformed payload (do not retry), `401` bad key, `413` too large, `415` unsupported encoding, `503` + `Retry-After` temporary failure (retry).

Metrics: `GET /actuator/prometheus` (needs the key), including `aiops.loki.dropped.events` by reason.

## Root-cause analysis quality

A small local model blends unrelated errors if it is shown them, so what the model sees matters more than which model it is. The orchestrator therefore:

1. sends the failing event's stack trace compacted ([`StackTraceCompactor`](src/main/java/ir/mehdiyasinzadeh/aiops/rca/StackTraceCompactor.java)): every exception header and every `Caused by`, the throw-site frames and the application frames are kept; runs of framework/JDK frames collapse into `... N framework frames omitted`;
2. adds **key facts** extracted from the trace (deepest exception, first application frame);
3. replaces other error events found in the surrounding lines with a one-line marker such as `[OTHER ERROR EVENT omitted: SQLException]`.

An opt-in benchmark replays real events against a real Ollama server and checks that each answer mentions the real cause and none of the neighbouring errors:

```bash
AIOPS_RCA_BENCHMARK=true AIOPS_LLM_BASE_URL=http://<ollama-host>:11434 \
  AIOPS_RCA_BENCHMARK_LABEL=mytry ./mvnw test -Dtest=RcaBenchmark   # report: target/rca-benchmark-mytry.md
```

Measured on `qwen2.5-coder:7b` (6 GB GPU): score 6/8 → 8/8, 6–11 s → 3–4 s per analysis. Design: [ADR 0006](docs/adr/0006-rca-input-hygiene_EN.md).

## Build and test

```bash
./mvnw test          # unit + integration tests (H2, no Docker needed; the LLM benchmark is skipped unless enabled)
./mvnw package       # runnable jar in target/
```
