package it.gov.innovazione.ndc.model.audit;

public enum ChangeKind {
    ADDED,
    REMOVED,
    MODIFIED,
    /** Asset presente in entrambi i grafi, ma almeno una lettura e' fallita: delta non calcolabile. */
    NOT_COMPUTED
}
