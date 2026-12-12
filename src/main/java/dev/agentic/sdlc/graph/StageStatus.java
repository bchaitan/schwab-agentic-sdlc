package dev.agentic.sdlc.graph;

/** Stage lifecycle states. See docs/ARCHITECTURE.md §2.2. */
public enum StageStatus {
    PENDING, RUNNING, RETRYING, AWAITING_INPUT, AWAITING_APPROVAL,
    SUCCEEDED, SKIPPED, FAILED, STALE, HALTED;

    /** Satisfies a downstream dependency. */
    public boolean satisfiesDependency() {
        return this == SUCCEEDED || this == SKIPPED;
    }

    /** May be picked up by the scheduler. */
    public boolean schedulable() {
        return this == PENDING || this == STALE || this == RETRYING || this == HALTED;
    }

    /** Waiting on a human. */
    public boolean blockedOnHuman() {
        return this == AWAITING_INPUT || this == AWAITING_APPROVAL;
    }
}
