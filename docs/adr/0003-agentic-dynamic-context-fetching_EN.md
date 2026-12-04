# 0003. Dynamic Agentic Context Expansion (NEED_MORE_LOGS Protocol) vs. Static Windowing or Vector RAG

* **Status:** Accepted
* **Date:** 2026-11-20
* **Decision Maker:** Mehdi Yasinzadeh
* **Scope:** AI Interaction Protocol & Contextual Log Retrieval

---

## 1. Context & Problem Statement

In production incident triage, an isolated stack trace does not always reveal the underlying root cause:
* Certain exceptions (such as code-level `NullPointerException` defects) contain 100% of the forensic evidence within the immediate stack trace.
* Other operational incidents (such as database connection pool exhaustion, network timeouts, or external service errors) leave vital causal evidence scattered in preceding lines logged seconds earlier.

Conventional fixed-window chunking approaches either:
1. Under-fetch context (e.g., fixed 10 lines), causing reasoning models to miss the upstream trigger.
2. Over-fetch context (e.g., sending 100 lines for every routine exception), wasting compute resources and diluting LLM reasoning.

---

## 2. Considered Alternatives

* **Alternative 1: Static Fixed-Size Slices:**  
  *Cons:* Inflexible, either truncating essential forensic context or inflating prompt latency.
* **Alternative 2: Vector Search RAG (Vector Databases):**  
  *Cons:* High ingestion latency for real-time streams; breaks temporal sequence and causal ordering of consecutive log lines.
* **Alternative 3: Agentic Dynamic Multi-Turn Context Expansion:**  
  Empowers the reasoning engine to autonomously assess context sufficiency and request targeted forensic lines.

---

## 3. Decision

We implemented **Alternative 3 (Agentic Multi-Turn Context Expansion)**:
1. During Turn 1, the incident is dispatched with baseline surrounding context.
2. If initial evidence is conclusive, the reasoning engine synthesizes the final diagnostic report (`DIAGNOSED`) in a single turn without delay.
3. If critical causal context is missing, the engine emits a structured `NEED_MORE_LOGS` directive specifying direction (`before/after`) and line count.
4. The orchestrator dynamically fetches the requested lines from the rolling circular buffer and resubmits the extended context in Turn 2 for final diagnosis.

---

## 4. Consequences & Trade-offs

### Positive Consequences:
* **Maximized Diagnostic Precision:** Successfully diagnoses both straightforward code defects and multi-step distributed failures.
* **Minimal Analytical Waste:** Avoids over-fetching for simple incidents while providing rich context where genuinely needed.
* **Strict Temporal Coherence:** Maintains consecutive temporal ordering without vector distortion.

### Negative Consequences / Trade-offs:
* Incidents demanding additional context incur an additional network turn, extending end-to-end latency to 10–12 seconds, which is well within acceptable operational SLA boundaries for complex incidents.

---

## 5. Implementation Notes (2026-12-04)

* The loop is owned by our code (`RootCauseAnalysisService`), not by model tool-calling, so limits and behaviour are the same for any model: max 3 turns, at most 50 lines per request and 150 extra lines in total, a forced `DIAGNOSED` on the last turn, one JSON repair attempt.
* Measured on `qwen2.5-coder:7b`: a single-turn analysis takes 3–4 s; a three-turn one about 11 s.
* After the input was compacted (ADR 0006) all four benchmark cases were diagnosed in one turn; `NEED_MORE_LOGS` still exists for cases that genuinely lack evidence, but the benchmark is too small to say how often that happens.
