package com.easyshell.server.ai.team.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/** Authenticated keyset cursor binds the stream kind, session, filter and snapshot. */
@Component
public class TeamCursor {
    private final ObjectMapper json;
    private final TeamDigests digests;

    public TeamCursor(ObjectMapper json, TeamDigests digests) { this.json = json; this.digests = digests; }

    public record Position(String kind, String sessionId, String topicId, long high, long position, long eventHigh) {
        public Position(String kind, String sessionId, String topicId, long high, long position) {
            this(kind, sessionId, topicId, high, position, high);
        }
    }

    public String encode(Position position) {
        try {
            String body = Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(position));
            return body + "." + digests.request("CURSOR", position.kind(), body, 1);
        } catch (TeamFailure e) { throw e; }
        catch (Exception e) { throw new TeamFailure(503, "CURSOR_UNAVAILABLE"); }
    }

    public Position decode(String cursor, String kind, String sessionId, String topicId) {
        try {
            if (cursor.length() > 4096) throw new IllegalArgumentException();
            String[] parts = cursor.split("\\.", -1);
            if (parts.length != 2) throw new IllegalArgumentException();
            String signature = digests.request("CURSOR", kind, parts[0], 1);
            if (!MessageDigest.isEqual(signature.getBytes(StandardCharsets.US_ASCII), parts[1].getBytes(StandardCharsets.US_ASCII))) {
                throw new IllegalArgumentException();
            }
            var p = json.readValue(Base64.getUrlDecoder().decode(parts[0]), Position.class);
            if (!kind.equals(p.kind()) || !sessionId.equals(p.sessionId())
                    || !java.util.Objects.equals(topicId, p.topicId()) || p.high() < 0 || p.position() < 0 || p.eventHigh() < 0) {
                throw new IllegalArgumentException();
            }
            return p;
        } catch (TeamFailure e) { throw e; }
        catch (Exception e) { throw new TeamFailure(400, "INVALID_CURSOR"); }
    }
}
