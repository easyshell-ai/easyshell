package com.easyshell.server.model.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.IOException;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JobResultRequest {

    private String jobId;
    private String agentId;
    @JsonDeserialize(using = ReportedIntegerDeserializer.class)
    private Integer status;
    @JsonDeserialize(using = ReportedIntegerDeserializer.class)
    private Integer exitCode;
    @JsonDeserialize(using = ReportedTextDeserializer.class)
    private String output;
    private String resultPayload;
    @JsonDeserialize(using = ReportedTextDeserializer.class)
    private String outputCoverage;

    /** Source-compatible constructor for callers written before H-2. */
    public JobResultRequest(String jobId, String agentId, Integer status, Integer exitCode, String output) {
        this(jobId, agentId, status, exitCode, output, null);
    }

    public JobResultRequest(String jobId, String agentId, Integer status, Integer exitCode, String output, String resultPayload) {
        this(jobId, agentId, status, exitCode, output, resultPayload, null);
    }

    /** Absence and invalid JSON types are never authoritative result codes. */
    public static Integer readReportedInteger(JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : null;
    }

    /** Match WebSocket textValue(): never turn nulls, numbers or booleans into output. */
    public static class ReportedTextDeserializer extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            return context.readTree(parser).textValue();
        }
    }

    // The HTTP fallback writes the same durable result as WebSocket, so it
    // must not coerce strings or fractional numbers into a successful code.
    public static class ReportedIntegerDeserializer extends JsonDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            return readReportedInteger(context.readTree(parser));
        }
    }
}
