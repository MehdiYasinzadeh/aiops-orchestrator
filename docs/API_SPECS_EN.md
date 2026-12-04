# API & Protocol Specifications: Inter-Service gRPC & Agentic LLM Protocols

## Product Name: Enterprise AIOps Incident & Root Cause Analysis Platform
* **Document Version:** 1.1.0 (updated 2026-12-04; §4 now describes the implemented protocol)
* **Status:** Approved
* **Inter-Service Transport Protocol:** **gRPC over HTTP/2 with Protocol Buffers (Protobuf) Serialization**
* **System Architect:** Mehdi Yasinzadeh

---

## 1. Inter-Service gRPC Architecture & Communication Flow

All internal communication across platform services (`aiops-orchestrator`, `aiops-laya-detector`, and high-throughput log shippers) is implemented using **gRPC over HTTP/2 and Protocol Buffers**:

### Key Advantages in Enterprise Log Monitoring:
1. **Sub-Millisecond Overhead & High Throughput:** Binary Protobuf serialization operates up to 10x faster and substantially more compact than bulky JSON payloads.
2. **Streaming Capabilities (Client/Server & Bidirectional Streaming):** Continuous, non-blocking log transmission over persistent HTTP/2 multiplexed streams without repetitive TCP handshake overhead.
3. **Strict Polyglot Type-Safety:** Strong contract enforcement where Java client stubs (Spring Boot) and Python server stubs are generated from authoritative `.proto` definitions.

```
+-------------------------------------------------------------------------------------------------+
|                                 Inter-Service gRPC Flow Architecture                            |
|                                                                                                 |
|   [Target Applications / Log Shippers]                                                          |
|                 │                                                                               |
|                 ▼ (OTLP HTTP /v1/logs  &  Kafka Topic: aiops.logs.raw)                          |
|   ┌─────────────────────────────┐                                                               |
|   │     aiops-orchestrator      │ <==== (gRPC AnomalyDetectorService) ====> [aiops-laya-detector] |
|   │  (Spring Boot 4.2 / Java 25)│                                           [ (Python gRPC Srv) ]
|   └─────────────┬───────────────┘                                                               |
|                 │                                                                               |
|                 ▼ (Local REST API / Strict JSON Protocol)                                       |
|   ┌─────────────────────────────┐                                                               |
|   │      Local LLM Runtime      │                                                               |
|   └─────────────────────────────┘                                                               |
+-------------------------------------------------------------------------------------------------+
```

---

## 2. Fast Anomaly Detector Protobuf Contract (`detector.proto`)

The authoritative Protocol Buffer (`.proto`) definition governing communication between the **Spring Boot Orchestrator** and the **Python Laya Detector**:

```protobuf
syntax = "proto3";

package aiops.detector.v1;

option java_multiple_files = true;
option java_package = "ir.mehdiyasinzadeh.aiops.grpc.detector";
option java_outer_classname = "DetectorProto";

// Tier-1 Ultra-Fast Anomaly Detection Service
service AnomalyDetectorService {
  // Evaluates a single candidate log window (Unary RPC)
  rpc ClassifyWindow (ClassifyWindowRequest) returns (ClassifyWindowResponse);

  // Evaluates continuous streaming log windows (Client Streaming RPC)
  rpc StreamClassifyWindows (stream ClassifyWindowRequest) returns (stream ClassifyWindowResponse);
}

// Request payload containing windowed log lines
message ClassifyWindowRequest {
  string window_id = 1;
  string service_name = 2;
  repeated string log_lines = 3;
  int64 start_line = 4;
  int64 end_line = 5;
  int64 timestamp_epoch_ms = 6;
}

// Classification state label
enum ClassificationLabel {
  LABEL_UNSPECIFIED = 0;
  NORMAL = 1;
  ERROR = 2;
}

// Response payload with evaluation verdict
message ClassifyWindowResponse {
  string window_id = 1;
  ClassificationLabel label = 2;
  float confidence = 3;
  string rule_triggered = 4;
  int64 evaluation_duration_micros = 5;
}
```

---

## 3. Log Ingestion Contracts (OTLP `/v1/logs` & Kafka)

Log intake from target Spring Boot services follows the Zero-Intrusion principle over two standard channels:
1. **Standard OTLP/HTTP (`POST /v1/logs`):**
   * Supports both default binary `application/x-protobuf` (`ExportLogsServiceRequest` per OpenTelemetry Java Agent / Spring Boot OTLP) and `application/json`.
   * Automatically maps `service.name`, `deployment.environment`, `severityText`, `thread.name`, and `exception.stacktrace` into the unified internal log model.
2. **Kafka Stream (`aiops.logs.raw` topic):**
   * Asynchronously consumes structured JSON logs with automatic plain-text fallback for zero-loss enterprise delivery.

---

## 4. Multi-Turn Agentic LLM Reasoning Protocol (as implemented)

The orchestrator talks to the local model through Spring AI (`ChatClient`) against Ollama (`/api/chat`). The reply is constrained with Ollama's structured output (`format` = JSON schema). The loop, limits and line fetching are done by our code (`RootCauseAnalysisService`), not by model tool-calling.

### 4.1. System prompt (essentials)
The model is an SRE who receives ONE failing event plus surrounding lines. Rules: answer in English; reply only with the JSON object; the failing event's stack trace is the primary evidence (the last "Caused by" is usually the real cause); other errors in the surrounding lines are marked `[OTHER ERROR EVENT ...]` and must not be mentioned or blended in; no invented facts; `root_cause` at most 3 sentences; `remediation` 2 to 5 concrete numbered steps about the failing event. Source: `RcaPrompts.SYSTEM`.

### 4.2. Turn 1 user message
```text
Service: {service_name}
Error signature: {RootException@Class.method}

FAILING EVENT
[ERROR] [{thread}] {logger} - {message}
{compacted stack trace: all exception headers and "Caused by" lines, throw-site and application
 frames, "... N framework frames omitted"}

KEY FACTS (extracted from the stack trace)
- Deepest exception: {last "Caused by" or first exception line}
- First application frame: {class.method(File.java:line)}

LOG LINES BEFORE THE ERROR (oldest first):   (up to 30, each clipped to 500 chars)
{plain lines; other error events appear as "[OTHER ERROR EVENT omitted, unrelated to the failing event: SQLException]"}

LOG LINES AFTER THE ERROR:                   (up to 10)
{...}
```
Limits: message 1500 chars, compacted trace 4000 chars. If the trace is longer, the number of application frames per block shrinks (15, 8, 4, 2) while every exception header stays.

### 4.3. Reply schema (flat, enforced by Ollama)
```json
{
  "status": "DIAGNOSED",                 // or "NEED_MORE_LOGS"
  "root_cause": "at most 3 sentences",
  "remediation": "1. ... 2. ...",
  "more_logs_direction": "BEFORE",       // BEFORE | AFTER | BOTH, only for NEED_MORE_LOGS
  "more_logs_count": 20,                 // 1..50
  "more_logs_reason": "what evidence is missing"
}
```
Required: `status`, `root_cause`, `remediation` (empty strings when `NEED_MORE_LOGS`). Severity is not part of the reply; the incident's severity is currently a fixed default.

### 4.4. Turn 2 and 3 (additional lines)
```text
Here are the additional log lines you requested.

ADDITIONAL LINES BEFORE (older, oldest first): ...
ADDITIONAL LINES AFTER (newer): ...
Reply with the JSON object again.
```

### 4.5. Limits and robustness

| Setting | Default | Meaning |
|---|---|---|
| `aiops.llm.max-turns` | 3 | the last turn is told it is final and must answer `DIAGNOSED` |
| `aiops.llm.context-before` / `context-after` | 30 / 10 | lines in turn 1 |
| `aiops.llm.per-request-max-lines` | 50 | cap per `NEED_MORE_LOGS` |
| `aiops.llm.max-extra-lines` | 150 | cap over all extra requests |
| `aiops.llm.queue-capacity` | 50 | pending incidents; extras are dropped and retried on recurrence |

An unparsable reply gets one repair request; code fences and `<think>` blocks are stripped. If the model still fails or keeps asking for more logs, the incident is saved as "Analysis inconclusive" with a pointer to manual review.
