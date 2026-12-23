package com.devflow.orchestration;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import java.time.Duration;

/** Activities are short database writes or SQS sends; Temporal retries them with backoff until the database or queue is back. */
final class ActivityDefaults {

    static final ActivityOptions OPTIONS = ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(30))
            .setRetryOptions(RetryOptions.newBuilder()
                    .setInitialInterval(Duration.ofSeconds(1))
                    .setBackoffCoefficient(2)
                    .setMaximumInterval(Duration.ofSeconds(30))
                    .setDoNotRetry(IllegalArgumentException.class.getName())
                    .build())
            .build();

    private ActivityDefaults() {
    }
}
