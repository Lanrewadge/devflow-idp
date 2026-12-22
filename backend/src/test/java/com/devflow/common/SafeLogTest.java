package com.devflow.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SafeLogTest {

    @Test
    void describesExceptionsWithoutTheirMessages() {
        RuntimeException error = new IllegalStateException("insert failed for alice",
                new RuntimeException("Key (email)=(alice@example.com) already exists"));
        assertThat(SafeLog.describe(error))
                .startsWith("java.lang.IllegalStateException <- java.lang.RuntimeException at com.devflow.common.SafeLogTest")
                .doesNotContain("alice", "insert failed", "already exists");
    }
}
