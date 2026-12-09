package com.easyshell.server.ai.memory;

public record ExperienceGeneration(String id, State state, int total, int saved, int skipped, int failed) {
    public enum State { NO_ELIGIBLE, QUEUED, RUNNING, COMPLETED, FAILED, INTERRUPTED }

    public boolean active() {
        return state == State.QUEUED || state == State.RUNNING;
    }
}
