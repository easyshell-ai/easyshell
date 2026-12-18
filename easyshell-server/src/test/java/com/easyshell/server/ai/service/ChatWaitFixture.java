package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest.CancelQuestion;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

/** A suspended ordinary askUser attempt, including its exact visible question version. */
final class ChatWaitFixture implements AutoCloseable {
    static final CancelQuestion CONSENT = new CancelQuestion("q1", 7);
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
    final JdbcTemplate jdbc = new JdbcTemplate(source);
    final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
    final TransactionTemplate transaction = new TransactionTemplate(manager);
    final ChatTurnService turns = new ChatTurnService(jdbc, manager, null);
    final AiChatContinuationService continuations = new AiChatContinuationService(jdbc, new ObjectMapper(), manager);
    private final String session;
    private final long actor;

    ChatWaitFixture(String session, long actor) {
        this.session = session;
        this.actor = actor;
        ReflectionTestUtils.setField(continuations, "chatTurns", turns);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,'chat',0)", session, actor);
        turns.onRunStarted(session, actor, "origin", null, null, true);
        var expiry = StorageTime.now().plusHours(1);
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,requested_by,request_type,question_text,
                    schema_json,state,request_version,expires_at)
                VALUES('q1',?,'origin',?,'ASK','Proceed?','{}','PENDING',7,?)
                """, session, actor, expiry);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                    wait_ref,pending_tool_call_id,pending_tool_name,state,context_fingerprint,payload_json,expires_at)
                VALUES('c1',?,?,'origin','MAIN','QUESTION','q1','call-1','askUser','WAITING','auth','private',?)
                """, session, actor, expiry);
        turns.onRunEnded(new ChatRunEndedEvent(session, "origin", "WAITING_INPUT", false, true));
    }

    String questionState() {
        return jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class);
    }

    JdbcChatRunStore runStore() {
        return new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper(), manager);
    }

    void admit(CancelQuestion cancel, String runId, Runnable bind) {
        var publish = transaction.execute(tx ->
                continuations.admitMessage(session, actor, cancel, runId, null, null, bind));
        publish.run();
    }

    @Override public void close() {
        jdbc.execute("SHUTDOWN");
    }
}
