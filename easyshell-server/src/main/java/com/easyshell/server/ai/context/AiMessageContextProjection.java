package com.easyshell.server.ai.context;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Pure projection logic; never deletes messages or transfers their original provenance. */
public final class AiMessageContextProjection {
    private AiMessageContextProjection() { }

    /** completedTurn is a trusted adapter fact, not a field accepted from HTTP. */
    public record MessageRef(String sourceSessionId, long messageId, String role, boolean completedTurn) {
        public MessageRef {
            if (sourceSessionId == null || sourceSessionId.isBlank() || sourceSessionId.length() > 64
                    || messageId <= 0 || !List.of("user", "assistant", "system", "tool").contains(role)) {
                throw new IllegalArgumentException("Invalid message provenance");
            }
            if (completedTurn && !"assistant".equals(role)) {
                throw new IllegalArgumentException("Only an assistant can complete a turn");
            }
        }
    }

    public record Reverted(List<MessageRef> active, List<MessageRef> excluded) {
        public Reverted {
            active = List.copyOf(active);
            excluded = List.copyOf(excluded);
        }
    }

    public static Reverted revert(List<MessageRef> current, long messageId) {
        List<MessageRef> checked = checked(current);
        int index = indexOf(checked, messageId);
        if (!"user".equals(checked.get(index).role())) {
            throw new IllegalArgumentException("Revert requires a user message boundary");
        }
        return new Reverted(checked.subList(0, index), checked.subList(index, checked.size()));
    }

    public static List<MessageRef> fork(List<MessageRef> current, long messageId,
                                        AiMessageContextRequests.Boundary boundary) {
        Objects.requireNonNull(boundary, "Explicit fork boundary required");
        List<MessageRef> checked = checked(current);
        int index = indexOf(checked, messageId);
        MessageRef selected = checked.get(index);
        if (boundary == AiMessageContextRequests.Boundary.BEFORE) {
            if (!"user".equals(selected.role())) {
                throw new IllegalArgumentException("BEFORE requires a user message boundary");
            }
            return List.copyOf(checked.subList(0, index));
        }
        if (!"assistant".equals(selected.role()) || !selected.completedTurn()) {
            throw new IllegalArgumentException("THROUGH requires a completed assistant turn");
        }
        return List.copyOf(checked.subList(0, index + 1));
    }

    public static List<MessageRef> append(List<MessageRef> current, MessageRef message) {
        List<MessageRef> checked = checked(current);
        Objects.requireNonNull(message, "Message provenance required");
        if (checked.stream().anyMatch(ref -> ref.messageId() == message.messageId())) {
            throw new IllegalArgumentException("Message is already in the context");
        }
        var next = new java.util.ArrayList<>(checked);
        next.add(message);
        return List.copyOf(next);
    }

    private static List<MessageRef> checked(List<MessageRef> current) {
        List<MessageRef> checked = List.copyOf(current);
        var ids = new HashSet<Long>();
        for (MessageRef ref : checked) {
            if (!ids.add(ref.messageId())) throw new IllegalArgumentException("Duplicate message provenance");
        }
        return checked;
    }

    private static int indexOf(List<MessageRef> current, long messageId) {
        for (int i = 0; i < current.size(); i++) {
            if (current.get(i).messageId() == messageId) return i;
        }
        throw new IllegalArgumentException("Message is not in the active context");
    }
}
