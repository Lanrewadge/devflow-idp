package com.devflow.common;

/** Describes an exception for logs by type and source line only, because messages can carry user data or SQL row values. */
public final class SafeLog {

    private SafeLog() {
    }

    public static String describe(Throwable error) {
        StringBuilder out = new StringBuilder();
        StackTraceElement origin = null;
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++, current = current.getCause()) {
            if (!out.isEmpty()) {
                out.append(" <- ");
            }
            out.append(current.getClass().getName());
            for (StackTraceElement frame : current.getStackTrace()) {
                if (frame.getClassName().startsWith("com.devflow.")) {
                    origin = frame;
                    break;
                }
            }
        }
        if (origin != null) {
            out.append(" at ").append(origin);
        }
        return out.toString();
    }
}
