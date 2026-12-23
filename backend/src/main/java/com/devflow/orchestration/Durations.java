package com.devflow.orchestration;

final class Durations {

    private Durations() {
    }

    /** 90 -> "90s", 1800 -> "30m", 259200 -> "72h". */
    static String describe(long seconds) {
        if (seconds % 3600 == 0) {
            return seconds / 3600 + "h";
        }
        return seconds % 60 == 0 ? seconds / 60 + "m" : seconds + "s";
    }
}
