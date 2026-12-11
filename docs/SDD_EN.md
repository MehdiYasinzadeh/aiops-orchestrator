# System Design Document (SDD)

## Product Name: Enterprise AIOps Incident & Root Cause Analysis Platform
* **Document Version:** 1.1.0 (updated 2026-12-04)
* **Status:** Approved; §7 tracks implementation status
* **Reference Document:** [PRD_EN.md](file:///Users/mehdi/IdeaProjects/aiops-orchestrator/docs/PRD_EN.md)
* **System Architect:** Mehdi Yasinzadeh

---

## 1. High-Level Architecture Overview

The platform is designed around a **Two-Tier Cognitive Architecture (System 1 & System 2)** to achieve an optimal balance between high-throughput log screening, minimal compute overhead, and deep diagnostic reasoning:

* **Tier 1 (System 1 - Anomaly Gatekeeper):** An ultra-fast, non-autoregressive classifier that evaluates sliding log windows in single-digit milliseconds, filtering out routine operations from anomalous events.
* **Tier 2 (System 2 - Deep Reasoning Engine):** A local, dedicated Large Language Model (Local LLM) runtime that analyzes only verified anomalous incidents, conducting deep multi-turn root cause analysis.
* **Core Orchestrator:** The central coordinator managing ingestion persistence, dynamic contextual buffers, signature-based debouncing, and diagnostic workflows.

```
+----------------------------------------------------------------------------------------------------+
|                                    Target Enterprise Microservices                                 |
|                               (Standard Stream / File / Socket Emitters)                           |
+-------------------------------------------------+--------------------------------------------------+
                                                  | (Real-time Log Ingestion)
                                                  v
+----------------------------------------------------------------------------------------------------+
|                               aiops-orchestrator (Spring Boot 4.2 / Java 25)                         |
|                                                                                                    |
|  +--------------------+     +-----------------------+     +-------------------------------------+  |
|  | 1. Ingestion Engine| --> | 2. Smart Labeler &    | --> | 3. Deduplication & Signature Extr.  |  |
|  | (Kafka + OTLP HTTP)|     |    Loki Micro-Batcher |     | (Caffeine Debounce & Rolling Buffer)|  |
|  +--------------------+     +-----------------------+     +------------------+------------------+  |
|                                        |                                     |                     |
|                                        v (REST /loki/api/v1/push)            | [Suspicious Windows]|
|                                [ Grafana Loki ]                              v                     |
|                                                       +-----------------------------------------+  |
|                                                       | 4. System-1 Client (gRPC / Protobuf)    |  |
|                                                       |    Evaluate: NORMAL vs ERROR            |  |
|                                                       +----------------------+------------------+  |
|                                                                              |                     |
|                                                          [If Verified Error] |                     |
|                                                                              v                     |
|                                                       +-----------------------------------------+  |
|                                                       | 5. Multi-Turn Agentic Controller        |  |
|                                                       |    Handle NEED_MORE_LOGS Protocol       |  |
|                                                       +----------------------+------------------+  |
|                                                                              |                     |
|                                                                              v                     |
|                                                       +-----------------------------------------+  |
|                                                       | 6. Persistence & Metrics Layer          |  |
|                                                       |    (Spring Data JPA / Liquibase / PG)   |  |
|                                                       +----------------------+------------------+  |
+------------------------------------------------------------------------------+---------------------+
                                                                               |
                              +------------------------------------------------+--------------------+
                              |                                                |                    |
                              v (gRPC / HTTP/2 Protobuf)                       v (REST /api/chat)   v (SQL / Read)
             +----------------------------------+            +-------------------+    +--------------------+
             |       aiops-laya-detector        |            |  Local LLM Runtime|    | aiops-observability|
             |       (gRPC Server / Python)     |            |  (Local Dedicated)|    | (Grafana Dashboard)|
             | - Non-autoregressive forward pass|            | - Deep RCA Engine |    | - Incident Table   |
             | - Sub-millisecond evaluation     |            | - Multi-Turn Loop |    | - Real-time Alert  |
             +----------------------------------+            +-------------------+    +--------------------+
```

---

## 2. Module Breakdown & Component Design

The platform is organized across modular, decoupled repositories (three core ones plus `aiops-demo-client`, a demo app that emits logs):

### 2.1. Central Orchestration Core (`aiops-orchestrator`)
The primary system backbone, built on **Java 25 LTS and Spring Boot 4.2.0** (leveraging native Virtual Threads under the root package `ir.mehdiyasinzadeh.aiops`):
1. **Unified Ingestion & Loki Pipeline:**
   * **Kafka Channel (`KafkaLogConsumer`):** Asynchronously consumes Spring Boot microservice logs (supporting standard JSON format with plain-text fallback) for zero-loss intake.
   * **OTLP Channel (`OtlpLogsController` on `/v1/logs`):** Standard Zero-Intrusion ingestion via **OpenTelemetry Protocol (OTLP/HTTP)** supporting both `application/x-protobuf` (Spring Boot / OTel SDK default) and `application/json`.
   * **Normalization (`NormalizedLogEvent`):** Converts inputs from both channels into a unified internal Java record.
   * **Smart Labeling & Loki Micro-Batcher:** Extracts low-cardinality labels (`service`, `env`, `level`, `category` such as `sql`, `database`, `network`, `auth`) and flushes micro-batches to Grafana Loki (`/loki/api/v1/push`) via `RestClient` with retry handling.
2. **Dynamic Context Buffer:**
   * Retains an in-memory rolling circular buffer containing surrounding preceding and succeeding log lines for every evaluated event.
3. **Signature Extractor & Deduplicator:**
   * Derives unified incident signatures from raw stack traces (`RootException@Class.Method`).
   * Aggregates and debounces recurring error storms using **Caffeine Cache**, preventing redundant LLM invocations.
4. **Agentic Multi-Turn Controller:**
   * Dispatches incidents with initial context to the Tier-2 reasoning model.
   * Processes model decisions: upon receiving a `NEED_MORE_LOGS` directive, dynamically extracts the requested surrounding lines from the context buffer and re-prompts the model for final synthesis.
5. **Persistence & Observability Layer:**
   * Persists diagnosed incidents to relational storage using Spring Data JPA.
   * Exposes operational telemetry (incident volume, evaluation latency, filtering ratio) via Spring Boot Actuator and Micrometer.

### 2.2. Fast Classification Microservice (`aiops-laya-detector`)
A lightweight inference service implemented in **Python 3.11 and gRPC**:
* Executes non-autoregressive model inference over sliding log windows in a single forward pass without token generation overhead.
* Exposes a high-performance gRPC service over HTTP/2 using Protocol Buffers (supporting Unary and Streaming calls) operating with sub-millisecond latency.
* Categorizes log slices decisively into `Normal` or `Error`.

### 2.3. Deployment & Observability Package (`aiops-observability`)
Contains container definitions, relational datastore setup, and dashboard configurations:
* Docker Compose manifests providing a turnkey deployment of relational storage and Grafana.
* Production-ready Grafana dashboard templates designed to display real-time incident tables: timestamp, service name, signature, occurrence count, root cause analysis, and actionable remediation steps.

### 2.4. Local Reasoning Runtime (Local LLM Runtime)
* Serves a dedicated, code-specialized reasoning model entirely offline within the private network.
* Complies with standard HTTP REST protocols (`/api/chat`).
* Hardware-agnostic design, deployable on standard enterprise server infrastructure and local compute environments.

---

## 3. Data Flow & Sequence Scenarios

### Scenario 1: Routine Log Processing (Fast Path)
```
[Log Stream] ---> [Orchestrator] ---> [Laya Detector]
                         |                   |
                         | <--- (Normal) ----+
                         v
                  [Dropped / Ignored] (Zero LLM Overhead)
```

### Scenario 2: Critical Incident with Sufficient Context (Single-Turn Triage)
```
[Log Stream] ---> [Orchestrator: Ingest & Deduplicate]
                         |
                         v [Check Window]
                  [Laya Detector] ---> [Status: ERROR]
                         |
                         v [Turn 1: Stacktrace + Context]
                  [Local LLM]
                         |
                         v [DIAGNOSED: Root Cause + Remediation]
                  [Orchestrator]
                         |
                         v [Persist & Publish]
                  [Relational DB] ---> [Grafana Live Table]
```

### Scenario 3: Complex Incident Requiring Contextual Expansion (Multi-Turn Agentic Loop)
```
[Orchestrator] ---------------- [Turn 1: Incident Log] ---------------> [Local LLM]
                                                                               |
                               <--- [NEED_MORE_LOGS: direction, count] -------+
       |
       v (Dynamically extract surrounding lines from rolling buffer)
[Orchestrator] ---------------- [Turn 2: Extended Context] ------------> [Local LLM]
                                                                               |
                               <--- [DIAGNOSED: Final JSON RCA] --------------+
       |
       +---> [Persist to Relational DB] ---> [Update Grafana Dashboard]
```

---

## 4. Data Persistence & Incident Records

Diagnosed incidents and AI-generated analytical summaries are maintained as official operational records for auditing, triage tracking, and dashboard rendering:

* **Persistent Datastore:** Relational database storage (such as PostgreSQL) for structured queryability and historical triage auditing.
* **Incident Entity Attributes:** Each diagnostic record captures the following attributes:
  - **Incident Signature (`incident_signature`):** Canonical hash/string of root exception and throwing class/method, preventing duplicate record creation.
  - **Source Metadata (`service_name`):** Target application or component originating the log event.
  - **Severity & Status (`severity`, `status`):** Criticality classification (Critical, High, Medium) and resolution lifecycle state.
  - **Temporal & Frequency Tracking (`first_seen_at`, `last_seen_at`, `occurrence_count`):** Initial occurrence timestamp, latest occurrence timestamp, and cumulative error count.
  - **Root Cause Summary (`root_cause_summary`):** Plain-language synthesis of the underlying technical failure.
  - **Actionable Remediation (`actionable_remediation`):** Ordered list of concrete technical steps to resolve the defect.
  - **Diagnostic Metrics (`diagnostic_turns`):** Number of reasoning turns required to reach final diagnosis.
* Designed modularly via Spring Data JPA to remain completely agnostic of specific database engines and schemas.

---

## 5. Resilience, Fault Tolerance & Scaling Patterns

1. **Circuit Breaker Pattern:**  
   External calls to classification and reasoning services are wrapped in resilience boundaries (implemented as a deadline plus an in-house circuit breaker in `GrpcDetectorClient`) with bounded timeouts to prevent thread exhaustion or cascading stalls.
2. **Graceful Degradation:**  
   In the event of temporary unavailability of the Tier-1 classifier, the orchestrator automatically falls back to an emergency critical-rule filter, ensuring continuous ingestion without pipeline collapse.
3. **Asynchronous Non-Blocking Pipeline:**  
   Log ingestion and buffer management execute decoupled from analytical inference, ensuring that variable LLM reasoning latency never throttles raw log intake.

---

## 6. Security, Network Perimeter & Data Isolation

* **Isolated Network Mesh:** All components communicate exclusively over internal, private networks (isolated Docker bridge or private Kubernetes pod network).
* **Zero External Egress:** The entire pipeline operates completely offline without internet connectivity requirements.
* **Complete Data Containment:** AI evaluation runs on-premises, guaranteeing that sensitive internal log streams never leave the enterprise perimeter.

---

## 7. Implementation Status & Deviations from the Design (as of 2026-12-04)

| Design item | State | Notes |
|---|---|---|
| Ingestion (OTLP/HTTP + Kafka), normalisation, smart labels, Loki micro-batcher | Implemented | API-key filter and Prometheus metrics added |
| Rolling context buffer, signature extractor, Caffeine debounce | Implemented | Buffer is per service with sequence numbers, so any slice around an event can be re-read |
| Tier-1 client (gRPC) with fallback | Implemented | Deadline + an in-house circuit breaker (not Resilience4j) + `FallbackRuleFilter`; detector service has rule tier and optional Laya model |
| Multi-turn controller (`NEED_MORE_LOGS`) | Implemented | The loop and limits live in our code, not in model tool-calling (see §8) |
| Persistence, dashboard | Implemented | `severity` is currently fixed (`CRITICAL`, status `OPEN`); the model does not assign severity yet |
| Secret / PII sanitisation before the buffer and the LLM | **Not implemented** | Planned; required before production use |
| Retention purge, RBAC on the dashboard | **Not implemented** | Dashboard access is whatever Grafana provides |
| Persian analysis output | **Not implemented** | Output is English only for now |
| Tier-2 model comparison | Pending | Current model: `qwen2.5-coder:7b` via Ollama on a 6 GB GPU |

## 8. Tier-2 Analysis Design (as implemented)

**Flow.** Only ERROR events (level ERROR/FATAL or carrying a stack trace) enter the analysis path; everything else only goes to Loki and the context buffer. `WindowAnalyzer` batches those events per service (20 events or 500 ms), counts signatures already inside their debounce window without calling the detector or the LLM, asks the detector about the rest, records the incident, and for NEW incidents (and RECURRING ones that still have no analysis) submits an `RcaRequest` to `RcaDispatcher`: one worker, bounded queue (50), de-duplicated per incident, so a slow model never blocks ingestion. `RootCauseAnalysisService` then runs up to 3 turns.

**Model access.** Spring AI `ChatClient` against Ollama; the reply is constrained by a JSON schema (`format`). The schema is flat: `status`, `root_cause`, `remediation`, `more_logs_direction`, `more_logs_count`, `more_logs_reason`.

**Context.** Turn 1 carries 30 lines before and 10 after the failing event. On `NEED_MORE_LOGS` the controller fetches at most 50 lines per request and 150 in total from the rolling buffer; the last turn is forced to `DIAGNOSED`. One repair attempt is made for invalid JSON; tolerated noise: code fences, `<think>` blocks. If all fails the incident is stored as inconclusive, never lost.

**Input hygiene (what the model sees).** Found by benchmark: a 7B model blends any other error that sits in its context (6/8). Fixes (8/8): compacted stack trace with every `Caused by` kept; extracted key facts; other error events in the surrounding lines reduced to a marker with only the exception type. Trade-off: if a neighbouring error truly caused the failing one, the model sees only its type. See ADR 0006.

**Quality gate.** `RcaBenchmark` (opt-in) replays real events against a real Ollama and scores "mentions the real cause" and "mentions no unrelated error". It is the regression test for any prompt or model change.
