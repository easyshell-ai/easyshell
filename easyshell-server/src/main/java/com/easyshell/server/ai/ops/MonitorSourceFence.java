package com.easyshell.server.ai.ops;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Source switches hold the same probe mutex as run allocation, evaluation and delivery. */
@Component
@RequiredArgsConstructor
public class MonitorSourceFence {
    private final AiOpsStore store;

    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(long probe, boolean resuming) {
        // Do not move the evaluation cursor at stop: committed readings still own the old boundary.
        // Fence again at resume in case a pre-stop evaluation produced an intent while paused.
        var bindings = new MonitorBindings(store);
        if (resuming) bindings.drained(probe);
        store.fenceMonitorStarts(probe, null, null, null);
        if (!resuming) return;

        // Raw history may already have been trimmed. Include every surviving high-water mark, even
        // those of disabled destinations, without renewing a binding or changing an open episode.
        long boundary = store.jdbc.queryForObject("""
                SELECT GREATEST(?,p.trigger_cutover_run_id,
                    COALESCE((SELECT MAX(t.after_run_id) FROM monitor_trigger t
                        WHERE t.probe_id=p.id AND t.retired=FALSE),0),
                    COALESCE((SELECT MAX(s.after_run_id) FROM monitor_subscription s
                        JOIN monitor_trigger t ON t.id=s.trigger_id
                        WHERE t.probe_id=p.id AND t.retired=FALSE AND s.retired=FALSE),0),
                    COALESCE((SELECT MAX(GREATEST(a.after_run_id,COALESCE(a.last_run_id,0)))
                        FROM ai_ops_signal_state a WHERE a.probe_id=p.id),0))
                FROM monitor_probe p WHERE p.id=?
                """, Long.class, bindings.boundary(probe), probe);
        store.jdbc.update("""
                UPDATE monitor_trigger SET after_run_id=?,measure_after=CURRENT_TIMESTAMP(6),
                    hit_count=0,clear_count=0,window_state_json=NULL,window_run_id=NULL,updated_at=CURRENT_TIMESTAMP(6)
                WHERE probe_id=? AND retired=FALSE
                """, boundary, probe);
        store.jdbc.update("""
                UPDATE monitor_subscription SET after_run_id=?,updated_at=CURRENT_TIMESTAMP(6)
                WHERE retired=FALSE AND trigger_id IN (
                    SELECT id FROM monitor_trigger WHERE probe_id=? AND retired=FALSE)
                """, boundary, probe);
        store.jdbc.update("UPDATE ai_ops_signal_state SET after_run_id=? WHERE probe_id=?", boundary, probe);
    }
}
