package com.devflow.orchestration;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** devflow.temporal.*: where the Temporal frontend is, whether this replica runs workers, and every workflow deadline. */
@ConfigurationProperties("devflow.temporal")
public record TemporalProperties(String target, String namespace, boolean workerEnabled, Deadlines timeouts, Drift drift) {

    public record Deadlines(Duration plan, Duration apply, Duration approval, Duration deploy, Duration drift) {
    }

    public record Drift(boolean scheduleEnabled, Duration interval) {
    }

    public Timeouts toTimeouts() {
        return new Timeouts(timeouts.plan().toSeconds(), timeouts.apply().toSeconds(), timeouts.approval().toSeconds(),
                timeouts.deploy().toSeconds(), timeouts.drift().toSeconds());
    }
}
