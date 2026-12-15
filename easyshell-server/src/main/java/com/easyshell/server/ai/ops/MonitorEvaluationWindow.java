package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.AiOpsModels.Evidence.Member;
import com.easyshell.server.common.time.StorageTime;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;

/** One bounded checkpoint per condition, independent of raw history retention and subscription count. */
final class MonitorEvaluationWindow {
    record Sample(long run, long version, LocalDateTime finished, double value, String unit, List<Member> members) {}
    record Checkpoint(long bucket, boolean closed, Sample latest, Boolean utcGrid) {}

    private final int seconds;
    private Checkpoint state;

    MonitorEvaluationWindow(int seconds, Checkpoint state) {
        this.seconds = seconds;
        this.state = state;
    }

    Checkpoint checkpoint() { return state; }
    void reset() { state = null; }

    /** Use the persisted slot grid, not completion order. Null decisions break continuity, never prove recovery. */
    void accept(LocalDateTime slot, int interval, Sample sample, Consumer<Sample> decide) {
        if (slot == null) return;
        long time = slot.toEpochSecond(StorageTime.OFFSET);
        long bucket = Math.floorDiv(time, seconds);
        if (state != null && !Boolean.TRUE.equals(state.utcGrid()) && StorageTime.OFFSET.getTotalSeconds() != 0) {
            // A legacy wall-clock bucket cannot identify an absolute window. Break the streak once;
            // neither replay its pending sample nor wait hours for a displaced cursor to catch up.
            decide.accept(null);
            state = null;
        }
        if (state != null) {
            if (bucket < state.bucket() || bucket == state.bucket() && state.closed()) return;
            if (bucket > state.bucket()) {
                // A single missed-slots marker can span the end of a window and many empty windows.
                if (!state.closed()) decide.accept(state.latest());
                if (bucket - state.bucket() > 1) decide.accept(null);
            } else if (sample == null) {
                sample = state.latest();
            }
        }
        // Once the next scheduled slot is outside the bucket, no more samples can belong to it.
        boolean closed = Math.floorDiv(time + interval, seconds) > bucket;
        if (closed) decide.accept(sample);
        state = new Checkpoint(bucket, closed, closed ? null : sample, true);
    }
}
