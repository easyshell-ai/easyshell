package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.attachment.AttachmentInputs;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.ops.OpsStartOrigin;
import com.easyshell.server.ai.orchestrator.RequestEvidence.Kind;
import com.easyshell.server.ai.orchestrator.RequestEvidence.Reference;
import com.easyshell.server.ai.orchestrator.RequestInputs.Input;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RequestInputsTest {
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private final RequestInputs inputs = new RequestInputs(jdbc, filter);

    @BeforeEach void attempts() {
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES
                    ('previous','chat',71,'COMPLETED'),('turn','chat',71,'COMPLETED')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status) VALUES
                    ('old','previous','chat',1,'COMPLETED'),('root','turn','chat',1,'SUSPENDED'),
                    ('resume','turn','chat',2,'COMPLETED')
                """);
    }

    @Test void usesOnlyCapturedInputsOfThisTurnThroughTheSelectedAttempt() {
        direct(1, "old", "CHAT", null, "older");
        direct(2, "root", "CHAT", null, "@knowledge:kb_test current");
        steer(3, "resume", "later");
        steer(4, "resume", "not in request");
        var snapshot = snapshot(ChatSessionLinks.NONE, message(1, "older"), message(2, "current"), message(3, "later"));
        assertEquals(List.of(hidden("MESSAGE"), included("current")), inputs.project("chat", 71, "turn", 1, snapshot));
        assertEquals(List.of(hidden("MESSAGE"), included("current"), included("later")),
                inputs.project("chat", 71, "turn", 2, snapshot));
        assertEquals(List.of(hidden("MESSAGE")), inputs.project("chat", 72, "turn", 2, snapshot));
        assertEquals(List.of(hidden("MESSAGE")), inputs.project("other", 71, "turn", 2, snapshot));
        jdbc.update("UPDATE ai_chat_input SET requested_by=72 WHERE message_id=2");
        assertEquals(List.of(hidden("MESSAGE")), project(message(2, "current")));
    }

    @Test void checksDigestAndActiveOriginalEvenWhenOtherMessagesHaveTheSameText() {
        direct(1, "root", "CHAT", null, "match");
        steer(2, "root", "match");
        jdbc.update("UPDATE ai_chat_message SET content='different' WHERE id=1");
        var missing = new Input("MESSAGE", "UNAVAILABLE", null);
        assertEquals(List.of(missing), project(message(1, "match")));
        jdbc.update("INSERT INTO ai_chat_context_state(session_id,revision) VALUES('chat',1)");
        jdbc.update("INSERT INTO ai_chat_context_revision(session_id,revision,operation,created_by) VALUES('chat',1,'APPEND',71)");
        jdbc.update("""
                INSERT INTO ai_chat_context_entry(session_id,revision,ordinal,source_session_id,source_message_id)
                VALUES('chat',1,0,'chat',1)
                """);
        assertEquals(List.of(missing), project(message(2, "match")));
        assertEquals(List.of(included("different")), project(message(1, "different")));
    }

    @Test void requiresHumanQueueProofAndLimitsTotalTextWithoutExposingPartialMessages() {
        String queued = "q".repeat(18_000);
        String followUp = "f".repeat(18_000);
        direct(1, "root", "CHAT", null, queued);
        jdbc.update("""
                UPDATE ai_chat_input SET delivery='QUEUE',queue_item_id=1,offered_as='queue',send_now=FALSE
                WHERE message_id=1
                """);
        steer(2, "root", followUp);
        assertEquals(List.of(included(queued), hidden("MESSAGE")), project(message(1, queued), message(2, followUp)));
        jdbc.update("UPDATE ai_chat_input SET offered_as=NULL WHERE message_id=1");
        assertEquals(List.of(new Input("MESSAGE", "UNAVAILABLE", null)), project(message(1, queued)));
    }

    @Test void ignoresSensitiveMessagesAndPrivilegedSourcesEvenWithMatchingPromptDigests() {
        direct(1, "root", "CHAT", null, "@record:ops:42 inspect");
        steer(2, "root", "Authorization: Basic aGVsbG93b3JsZA==");
        steer(3, "root", "password=private remainder");
        steer(4, "root", "unverified");
        jdbc.update("UPDATE ai_chat_input SET source_ref='private-ref' WHERE message_id=4");
        assertEquals(List.of(hidden("MESSAGE")), project(message(1, "inspect"),
                message(2, "Authorization: Basic aGVsbG93b3JsZA=="), message(3, "password=*** remainder"),
                message(4, "unverified")));
    }

    @Test void collapsesSeparateMaterialMediaAndDatabaseBindingsWithoutLeakingFileProofs() {
        direct(1, "root", "CHAT", null, "with material");
        steer(2, "root", "with image");
        steer(3, "root", "bound");
        jdbc.update("""
                INSERT INTO ai_chat_attachment(id,original_name,media_type,size_bytes,uploader_user_id,
                    session_id,message_id,extracted_text,created_at)
                VALUES('file','secret.txt','text/plain',9,71,'chat',3,'not public',CURRENT_TIMESTAMP)
                """);
        var proof = new AttachmentInputs.Part("private-file", "revision", AttachmentInputs.Kind.IMAGE, null, "digest");
        assertEquals(List.of(hidden("ATTACHMENT")), project(message(1, "with material"),
                new Reference(Kind.ATTACHMENT, "chat", 1L, "private", null, null, List.of()),
                new Reference(Kind.MESSAGE, "chat", 2L, RequestEvidence.digest("with image"), null, null, List.of(proof)),
                message(3, "bound")));
    }

    @Test void specialInputsAndLongHistoryYieldOnlyBoundedTypedMarkers() {
        direct(1, "root", "SCAN_MANUAL", "42", "internal task");
        var refs = new ArrayList<Reference>();
        refs.add(message(1, "internal task"));
        for (long n = 2; n < 2000; n++) refs.add(message(n, "older"));
        for (var kind : List.of(Kind.REPORT, Kind.DELEGATION, Kind.SKILL, Kind.CHECKPOINT, Kind.WITHHELD, Kind.UNAVAILABLE)) {
            var ref = new Reference(kind, "private-session", null, "private-digest", 91L, 82L, List.of());
            refs.add(ref);
            refs.add(ref);
        }
        assertEquals(List.of(hidden("MESSAGE"), hidden("REPORT"), hidden("DELEGATION"), hidden("SKILL"),
                hidden("CHECKPOINT"), hidden("WITHHELD"), new Input("UNAVAILABLE", "UNAVAILABLE", null)),
                project(refs.toArray(Reference[]::new)));
        assertEquals(List.of(hidden("MESSAGE")), project(message(1, "internal task")));
    }

    @Test void verifiesCapturedConfigurationOriginAndDisplaysOnlyItsObjective() {
        var origin = new OpsStartOrigin(OpsStartOrigin.Kind.MANUAL_RUN, 71L, null);
        var links = new ChatSessionLinks(new ChatSessionLinks.Operations(12, 2L, 71, null, "root", origin), null, false);
        String envelope = """
                {"start":{"action":"CONFIGURE_EXISTING_PLAN","trigger":"MANUAL_RUN","planId":12,"planVersion":2},
                 "scope":{"hosts":[{"id":"internal-host","generation":3}]},
                 "input":{"kind":"TASK_START","objective":"inspect"}}
                """;
        direct(1, "root", "OPS_MANUAL", "12", envelope);
        var snapshot = snapshot(links, message(1, filter.filter(envelope)));
        assertEquals(List.of(new Input("CONFIGURATION_OBJECTIVE", "INCLUDED", "inspect")),
                inputs.project("chat", 71, "turn", 2, snapshot));
        jdbc.update("UPDATE ai_chat_input SET source_ref='13' WHERE message_id=1");
        assertEquals(List.of(new Input("MESSAGE", "UNAVAILABLE", null)), inputs.project("chat", 71, "turn", 2, snapshot));
        jdbc.update("UPDATE ai_chat_input SET source_ref='12' WHERE message_id=1");
        String privateTask = envelope.replace("inspect", "password=private");
        jdbc.update("UPDATE ai_chat_message SET content=? WHERE id=1", privateTask);
        assertEquals(List.of(hidden("CONFIGURATION_OBJECTIVE")), inputs.project("chat", 71, "turn", 2,
                snapshot(links, message(1, filter.filter(privateTask)))));
    }

    private void direct(long id, String run, String kind, String source, String content) {
        jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(?,'chat','user',?)", id, content);
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,delivery,source_ref,message_id)
                VALUES('chat',?,71,71,?,'DIRECT',?,?)
                """, run, kind, source, id);
    }

    private void steer(long id, String run, String content) {
        jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(?,'chat','user',?)", id, content);
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,delivery,message_id,
                    queue_item_id,offered_as,send_now,delivered_digest)
                VALUES('chat',?,71,71,'CHAT','STEER',?,?,'steer',FALSE,?)
                """, run, id, id, RequestEvidence.digest(content));
    }

    private List<Input> project(Reference... refs) {
        return inputs.project("chat", 71, "turn", 2, snapshot(ChatSessionLinks.NONE, refs));
    }

    private static RequestEvidence.Snapshot snapshot(ChatSessionLinks links, Reference... refs) {
        var audience = new RequestEvidence.Audience(false, links, List.of(), List.of(), null, null, null, null, null, null);
        return new RequestEvidence.Snapshot(1, ChatExecutionMode.BUILD, audience, List.of(), null, List.of(refs),
                false, null, null, 0, null, List.of());
    }

    private static Reference message(long id, String prompt) {
        return new Reference(Kind.MESSAGE, "chat", id, RequestEvidence.digest(prompt), null, null, List.of());
    }

    private static Input hidden(String kind) { return new Input(kind, "WITHHELD", null); }
    private static Input included(String prompt) { return new Input("MESSAGE", "INCLUDED", prompt); }
}
