package com.bkanent.rag.evaluation;

import java.util.HashMap;
import java.util.Map;

/** 单个千问回放窗口内，只比较同一用途和同一请求字节对应的数值摘要。 */
final class RagDevOutputGuard {
    private record Input(String purpose, String requestHash) {}
    private record Output(int callId, String valueHash) {}

    private final Map<Input, Output> first = new HashMap<>();
    private boolean stopped;

    synchronized void check(int callId, String purpose, String requestHash, String valueHash) {
        if (stopped) throw new IllegalStateException("本窗口已因模型输出漂移停止");
        var previous = first.putIfAbsent(new Input(purpose, requestHash), new Output(callId, valueHash));
        if (previous != null && !previous.valueHash().equals(valueHash)) {
            // 同一请求即使最终名次未变也须停。只输出用途和两次调用编号，便于核对原始记录。
            stopped = true;
            System.out.println("T05 STOP MODEL_OUTPUT_DRIFT " + purpose + " " + previous.callId() + " " + callId);
            throw new IllegalStateException("同一模型请求的数值摘要变化");
        }
    }
}
