package com.easyshell.server.ai.service;

import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Objects;

/** Server-only input to one admission. A lookup or a later turn does not inherit the launch. */
public sealed interface ChatLaunch {
    enum Entry implements ChatLaunch { ORDINARY, OPERATIONS }

    record RepairReview(long incidentId) implements ChatLaunch {
        public String ref() { return "ops:" + incidentId; }
    }

    record DraftReceipt(String draftId, long actor, String session, String provider, String model,
                        Long eventId, String kind) implements ChatLaunch {
        String reference() { return eventId == null ? draftId : draftId + ":" + eventId; }
    }

    record Queued(long itemId) implements ChatLaunch {
        public Queued {
            if (itemId <= 0) throw new IllegalArgumentException("Invalid queue item");
        }
    }

    record Report(SubagentTerminalNotificationService.Notification notification) implements ChatLaunch {
        public Report { Objects.requireNonNull(notification); }
    }

    record Generation(FindingScriptRef ref) implements ChatLaunch {
        public Generation { Objects.requireNonNull(ref); }
    }

    record Schedule(long taskId, String occurrenceId, int version, boolean manual, Long requestedBy) {
        public Schedule(long taskId, String occurrenceId, int version, ScheduleTrigger trigger) {
            this(taskId, occurrenceId, version, trigger.manual(), trigger.requestedBy());
        }

        public Schedule {
            if (taskId <= 0 || occurrenceId == null || occurrenceId.isBlank() || version <= 0
                    || requestedBy != null && (!manual || requestedBy <= 0)) {
                throw new IllegalArgumentException("Invalid schedule occurrence");
            }
        }
    }

    record Investigation(long scanId, long actorId, String sessionId, String failedRunId, Schedule schedule)
            implements ChatLaunch {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        public record Target(String agentId, long generation, String hostname, String ip) {}

        /** Project only captured task facts, never the policy, provider settings or launch credentials. */
        public record Input(String type, String source, String objective, String scope, List<Target> targets) {}

        public Input input(String objective, String scope, List<Target> targets) {
            return new Input("TASK_START", ChatInputs.investigation(this).kind().name(), objective, scope,
                    List.copyOf(targets));
        }

        public Investigation {
            if (scanId <= 0 || actorId <= 0 || sessionId == null || sessionId.isBlank()
                    || schedule != null && schedule.manual() && schedule.requestedBy() == null
                    || failedRunId != null && (failedRunId.isBlank() || schedule != null)) {
                throw new IllegalArgumentException("Invalid investigation launch");
            }
        }

        public HostSecurityScanType type() {
            return schedule == null ? HostSecurityScanType.MANUAL : HostSecurityScanType.SCHEDULED;
        }
    }
}
