package com.bkanent.agent.orchestration;

/** Waiting is a suspension of dispatch, never a terminal business result. */
public final class AsyncRunStatus {
    private AsyncRunStatus() {}
    public static boolean terminal(String status) {
        return "COMPLETED".equalsIgnoreCase(status) || "FAILED".equalsIgnoreCase(status)
                || "CANCELED".equalsIgnoreCase(status) || "CANCELLED".equalsIgnoreCase(status);
    }
    /** Legacy runner outcomes use the same terminal semantics in the ledger and SSE. */
    public static String resultEventSuffix(String status) {
        if ("COMPLETED".equalsIgnoreCase(status)) {
            return ".completed";
        }
        if ("FAILED".equalsIgnoreCase(status)) {
            return ".failed";
        }
        if (terminal(status)) {
            return ".cancelled";
        }
        return ".status";
    }

    public static boolean suspended(String status) {
        return "WAITING_USER_INPUT".equalsIgnoreCase(status) || "WAITING_USER_APPROVAL".equalsIgnoreCase(status);
    }
    public static boolean stopStatusStream(String status) { return terminal(status) || suspended(status); }
}
