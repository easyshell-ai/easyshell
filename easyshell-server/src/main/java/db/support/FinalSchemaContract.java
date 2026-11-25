package db.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

/** Candidate physical-schema boundary only. Does not claim JPA/consumer compatibility. */
public final class FinalSchemaContract {
    private FinalSchemaContract() {}
    public static Set<String> tables() {
        try(var in=FinalSchemaContract.class.getResourceAsStream("/db/final-schema/tables.txt")) {
            if(in==null)throw new IOException("Missing final table manifest");
            return Collections.unmodifiableSet(new TreeSet<>(new String(in.readAllBytes(),StandardCharsets.UTF_8).lines().filter(s->!s.isBlank()).toList()));
        } catch(IOException failure){throw new IllegalStateException("Cannot read final table manifest",failure);}
    }
    public static List<String> verify(Connection c)throws SQLException {
        List<String> failures=new ArrayList<>();
        Set<String> actual=new TreeSet<>();
        Map<String,Set<String>> columns=new HashMap<>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT table_name,column_name FROM information_schema.columns WHERE table_schema=SCHEMA()")) {
            while(r.next()) {
                String table=r.getString(1).toLowerCase(Locale.ROOT);
                if(table.equals("flyway_schema_history"))continue;
                actual.add(table);
                columns.computeIfAbsent(table,k->new HashSet<>()).add(r.getString(2).toLowerCase(Locale.ROOT));
            }
        }
        for(String table:tables())if(!actual.contains(table))failures.add("MISSING_TABLE:"+table);
        for(String table:actual)if(!tables().contains(table))failures.add("UNEXPECTED_TABLE:"+table);
        Map<String,Set<String>> chatColumns=Map.of(
                "ai_chat_session",Set.of("id","user_id","title","provider","message_count","parent_session_id","agent_name","summary_generated","created_at","updated_at","workspace_cluster_id","resource_agent_id","archived_at"),
                "ai_chat_message",Set.of("id","session_id","role","content","tool_call_id","tool_name","process_data","server_tool_results_json","server_target_refs_json","created_at","updated_at"),
                "ai_chat_submission",Set.of("user_id","key_digest","request_digest","state","run_id","session_id","created_at"),
                "ai_chat_context_state",Set.of("session_id","revision","restore_revision","branch_source_session_id","branch_from_message_id","branch_boundary"),
                "ai_chat_context_revision",Set.of("session_id","revision","operation","created_by","created_at"),
                "ai_chat_context_entry",Set.of("session_id","revision","ordinal","source_session_id","source_message_id"),
                "ai_chat_context_fork_key",Set.of("actor_user_id","key_digest","request_digest","result_session_id"),
                "ai_chat_turn",Set.of("id","session_id","user_id","status","active_run_id","approval_task_id","question_id","authorization_digest","runtime_digest","last_error","created_at","updated_at","finished_at","version"),
                "ai_chat_run_attempt",Set.of("run_id","turn_id","session_id","attempt_no","status","assistant_message_id","last_error","started_at","finished_at"),
                "ai_chat_continuation",Set.of("id","session_id","user_id","suspended_run_id","loop_kind","wait_kind","wait_ref","pending_tool_call_id","pending_tool_name","state","version","payload_version","payload_json","context_fingerprint","authorization_digest","runtime_digest","answer_json","parent_continuation_id","created_at","expires_at","resolved_at"));
        chatColumns.forEach((table,names)->{
            var found=columns.getOrDefault(table,Set.of());
            names.stream().sorted().filter(name->!found.contains(name)).forEach(name->failures.add("MISSING_COLUMN:"+table+"."+name));
            found.stream().sorted().filter(name->!names.contains(name)).forEach(name->failures.add("UNEXPECTED_COLUMN:"+table+"."+name));
        });
        Map<String,Set<String>> forbidden=Map.of(
                "agent_definitions",Set.of("max_iterations"),
                "ai_chat_session",Set.of("mode","runtime_mode","team_schema_version","team_enabled_at","coordinator_participant_id"),
                "ai_chat_message",Set.of("topic_id","sender_participant_id","consultation_call_id","work_item_id","call_id"));
        forbidden.forEach((table,names)->names.stream().sorted().filter(columns.getOrDefault(table,Set.of())::contains).forEach(name->failures.add("LEGACY_COLUMN:"+table+"."+name)));
        return List.copyOf(failures);
    }
}
