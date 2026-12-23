package com.devflow.orchestration;

/** How long a workflow waits for each step, in seconds; passed in the input so a replay always sees the same values. */
public record Timeouts(long planSeconds, long applySeconds, long approvalSeconds, long deploySeconds, long driftSeconds) {
}
