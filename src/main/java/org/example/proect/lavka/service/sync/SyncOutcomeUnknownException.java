package org.example.proect.lavka.service.sync;

/** A dispatched Woo write has no durable, complete receipt. Never replay it automatically. */
public class SyncOutcomeUnknownException extends RuntimeException {
    public SyncOutcomeUnknownException() { super("WOO_WRITE_OUTCOME_UNKNOWN"); }
    public SyncOutcomeUnknownException(FullSyncDiagnostic.Stage stage, Throwable cause) {
        super("WOO_WRITE_OUTCOME_UNKNOWN", cause);
        FullSyncDiagnostic.mark(stage, this);
    }
}
