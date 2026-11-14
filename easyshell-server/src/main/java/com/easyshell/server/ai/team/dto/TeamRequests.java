package com.easyshell.server.ai.team.dto;

import com.easyshell.server.ai.team.entity.TeamTypes.MentionPurpose;
import com.easyshell.server.ai.team.entity.TeamTypes.SessionMode;
import com.easyshell.server.ai.team.entity.TeamTypes.OperationType;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** Write allowlists apply to nested objects as well as the request envelope. */
public final class TeamRequests {
    private TeamRequests() {}

    public abstract static class StrictRequest {
        @JsonAnySetter
        public final void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("INVALID_REQUEST");
        }
    }

    @Getter @Setter
    public static final class CreateSession extends StrictRequest {
        private String title;
        @JsonDeserialize(using = SessionModeString.class)
        private SessionMode mode = SessionMode.DIRECT;
        private String resourceAgentId;
    }

    @Getter @Setter
    public static final class Revision extends StrictRequest {
        @JsonDeserialize(using = RevisionString.class)
        private String expectedRevision;
    }

    @Getter @Setter
    public static final class Invite extends StrictRequest {
        private String registeredIdentityRef;
        @JsonDeserialize(using = RevisionString.class)
        private String expectedRevision;
    }

    @Getter @Setter
    public static final class CreateTopic extends StrictRequest {
        private String title;
        @JsonDeserialize(using = RevisionString.class)
        private String expectedRevision;
    }

    @Getter @Setter
    public static final class Mention extends StrictRequest {
        private String participantId;
        @JsonDeserialize(using = MentionPurposeString.class)
        private MentionPurpose purpose;
    }

    @Getter @Setter
    public static final class SendMessage extends StrictRequest {
        private String topicId;
        private String content;
        private List<Mention> mentions = List.of();
        private String replyToMessageId;
        @JsonDeserialize(using = RevisionString.class)
        private String expectedTopicRevision;
    }

    @Getter @Setter
    public static final class ReceptionLookup extends StrictRequest {
        @JsonDeserialize(using = OperationTypeString.class)
        private OperationType operationType;
        private String idempotencyKey;
    }

    @Getter @Setter
    public static final class CreationLookup extends StrictRequest {
        private String idempotencyKey;
    }

    public static final class OperationTypeString extends StrictEnum<OperationType> {
        public OperationTypeString() { super(OperationType.class); }
    }

    /** Jackson must not coerce an already rounded JSON number to a revision string. */
    public static final class RevisionString extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) throws java.io.IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return (String) context.handleUnexpectedToken(String.class, parser);
            }
            return parser.getText();
        }
    }

    /** Field-local parsing bypasses Jackson's numeric and configurable enum coercions. */
    private abstract static class StrictEnum<E extends Enum<E>> extends JsonDeserializer<E> {
        private final Class<E> type;

        StrictEnum(Class<E> type) { this.type = type; }

        @Override
        public final E deserialize(JsonParser parser, DeserializationContext context) throws java.io.IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                throw JsonMappingException.from(parser, "INVALID_REQUEST");
            }
            try {
                E value = Enum.valueOf(type, parser.getText());
                if (!allowed(value)) throw new IllegalArgumentException();
                return value;
            } catch (IllegalArgumentException e) {
                throw JsonMappingException.from(parser, "INVALID_REQUEST");
            }
        }

        protected boolean allowed(E value) { return true; }

        @Override
        public final E getNullValue(DeserializationContext context) throws JsonMappingException {
            throw JsonMappingException.from(context.getParser(), "INVALID_REQUEST");
        }
    }

    public static final class SessionModeString extends StrictEnum<SessionMode> {
        public SessionModeString() { super(SessionMode.class); }
    }

    public static final class MentionPurposeString extends StrictEnum<MentionPurpose> {
        public MentionPurposeString() { super(MentionPurpose.class); }
        @Override protected boolean allowed(MentionPurpose value) { return value == MentionPurpose.ADDRESS; }
    }
}
