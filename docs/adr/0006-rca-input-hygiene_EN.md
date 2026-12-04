# 0006. RCA Input Hygiene: Stack-Trace Compaction and Isolation of Unrelated Errors

* **Status:** Accepted
* **Date:** 2026-12-04
* **Decision Maker:** Mehdi Yasinzadeh
* **Scope:** What the Tier-2 model is shown (prompt content)

---

## 1. Context & Problem Statement

The first working RCA often mixed unrelated errors: for a Hikari pool timeout the model also blamed a SQL syntax error and a NullPointerException that merely sat in the surrounding log lines. The open question was whether the model was too weak (and needed a bigger model or fine-tuning) or whether our prompt was at fault.

A real Spring/Hibernate trace also showed the second risk: 40 frames, mostly framework, with the real "Caused by" far down, which a character limit could cut off.

## 2. Considered Alternatives

* **A. Bigger model / fine-tuning.** Costly, needs more GPU or downloads, and would not remove the cause (the model is *shown* the other errors).
* **B. Send the raw trace, only truncate by length.** Risks losing the "Caused by" and wastes tokens on framework frames.
* **C. Clean the input** (compact the trace, extract facts, neutralise other errors). Cheap, deterministic, model-independent.

## 3. Decision

We chose **C**, validated with a benchmark (`RcaBenchmark`: real events, real Ollama, checks "mentions real cause" and "mentions no unrelated error"):

1. `StackTraceCompactor` keeps every exception header and `Caused by`, the first three frames of each block, and the application frames (framework list in `FrameworkPackages`, shared with the signature extractor); other runs collapse to `... N framework frames omitted`. Budget 4000 chars, shrinking application frames per block (15, 8, 4, 2) before anything else.
2. The prompt adds **key facts**: deepest exception and first application frame.
3. Other error events in the surrounding lines become `[OTHER ERROR EVENT omitted, unrelated to the failing event: <ExceptionType>]`. A first attempt that kept their first line and exception message still scored 7/8: a 7B model blends any detail it can see.
4. The system prompt states that the failing event's trace is the primary evidence and that marked errors must not be mentioned.

## 4. Consequences

* Result on `qwen2.5-coder:7b`: **6/8 → 8/8** (two runs), 6–11 s → 3–4 s per analysis. The problem was our input, not the model.
* Fine-tuning and a bigger model are not needed for this class of problem; a model comparison stays on the roadmap for general quality.
* Trade-off: a neighbouring error that genuinely caused the failure is visible only by type. A future refinement could include it only when the stack trace or timing links them.
* The benchmark covers four cases; add real customer-like cases before trusting the score as a general quality figure.
* Test fixtures are anonymised; real customer traces must never be committed.
