package ir.mehdiyasinzadeh.aiops.incident;

/** What happened when an error occurrence was recorded. */
public enum IncidentOutcome {
    /** First time this (service, signature) was seen: a new incident now needs root-cause analysis. */
    NEW,
    /** Known incident seen again after the debounce window: counter updated, no new incident. */
    RECURRING,
    /** Repeat inside the debounce window: counter updated only (no LLM work). */
    DEBOUNCED
}
