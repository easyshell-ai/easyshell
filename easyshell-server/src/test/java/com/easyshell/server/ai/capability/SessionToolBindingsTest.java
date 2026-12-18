package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.capability.CapabilityRegistry.Effect;
import com.easyshell.server.ai.capability.CapabilityRegistry.Identity;
import com.easyshell.server.ai.capability.CapabilityRegistry.ScopeKind;
import com.easyshell.server.ai.capability.SessionToolBindings.Selection;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;

class SessionToolBindingsTest {
    private static final Identity LOCAL = new Identity("searchKnowledge", Origin.LOCAL_KNOWLEDGE,
            Effect.READ, ScopeKind.SOURCE, 1, "", "a".repeat(64));
    private static final Identity EXTERNAL = new Identity("searchKnowledge", Origin.EXTERNAL_KNOWLEDGE,
            Effect.OUTBOUND, ScopeKind.SOURCE, 1, "b".repeat(64), LOCAL.definitionDigest());
    private static final Identity WEB = new Identity("webSearch", Origin.WEB_SEARCH,
            Effect.OUTBOUND, ScopeKind.GLOBAL, 1, "", "c".repeat(64));

    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
    private final ObjectMapper mapper = new ObjectMapper();
    private final SessionToolBindings store = new SessionToolBindings(db, mapper);

    @BeforeEach void session() {
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',7,'Session',0)");
    }

    @Test void reloadPreservesExactIdentitiesAndOrderAcrossDifferentInitialOffers() {
        var initial = new ArrayList<>(List.of(WEB, LOCAL));
        var first = store.open("chat", initial);
        initial.clear();
        assertThat(first.tools()).containsExactly(WEB, LOCAL);
        var reopened = new SessionToolBindings(db, mapper);
        assertThat(reopened.open("chat", List.of(EXTERNAL))).isEqualTo(first);
        assertThat(reopened.replace("chat", first.revision(), List.of(LOCAL, WEB))).isEqualTo(first);
        var changed = reopened.replace("chat", first.revision(), List.of(WEB, EXTERNAL));
        assertThat(changed).isEqualTo(new Selection(first.revision() + 1, List.of(WEB, EXTERNAL)));
        assertThat(store.open("chat", List.of())).isEqualTo(changed);
    }

    @Test void emptySelectionsSurviveReloadAndStaleWritesWithoutAffectingChildren() {
        db.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id)
                VALUES('child',7,'Child',0,'chat')
                """);
        var first = store.open("chat", List.of(WEB));
        var child = store.open("child", List.of());
        assertThat(child.tools()).isEmpty();
        assertThat(store.open("child", List.of(WEB))).isEqualTo(child);
        var bound = store.replace("child", child.revision(), List.of(LOCAL));
        var cleared = store.replace("chat", first.revision(), List.of());
        assertThat(cleared.tools()).isEmpty();
        assertThat(store.replace("chat", first.revision(), List.of(WEB, LOCAL))).isEqualTo(cleared);
        assertThat(new SessionToolBindings(db, mapper).open("chat", List.of(WEB))).isEqualTo(cleared);
        assertThat(store.open("child", List.of())).isEqualTo(bound);
    }

    @Test void deletionRemovesBindingsAndReplaceNeverCreatesThem() {
        assertThatIllegalStateException().isThrownBy(() -> store.replace("chat", 0, List.of(WEB)));
        var first = store.open("chat", List.of(LOCAL));
        db.update("DELETE FROM ai_chat_session WHERE id='chat'");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_session_tool_binding", Integer.class)).isZero();
        assertThatIllegalStateException().isThrownBy(() -> store.open("chat", List.of(WEB)));
        assertThatIllegalStateException().isThrownBy(() -> store.replace("chat", first.revision(), List.of(WEB)));
    }

    @Test void duplicateKeysAndCorruptRowsCannotResetOrPartiallyReplaceASelection() throws Exception {
        assertThatIllegalArgumentException().isThrownBy(() -> store.open("chat", List.of(LOCAL, LOCAL)));
        var first = store.open("chat", List.of(WEB));
        assertThatIllegalArgumentException().isThrownBy(() ->
                store.replace("chat", first.revision(), List.of(LOCAL, EXTERNAL)));
        assertThat(store.open("chat", List.of())).isEqualTo(first);
        for (var json : List.of("[{}]", "[] trailing", mapper.writeValueAsString(List.of(LOCAL, EXTERNAL)))) {
            db.update("UPDATE ai_chat_session_tool_binding SET tools_json=? WHERE session_id='chat'", json);
            assertThatIllegalStateException().isThrownBy(() -> store.open("chat", List.of(WEB)));
            assertThatIllegalStateException().isThrownBy(() -> store.replace("chat", first.revision(), List.of()));
        }
    }

    @Test void concurrentInitializersAndWritersEachObserveOneWinner() throws Exception {
        var other = new SessionToolBindings(db, mapper);
        var first = race(() -> store.open("chat", List.of(LOCAL)), () -> other.open("chat", List.of(WEB)));
        assertThat(first.tools()).isIn(List.of(LOCAL), List.of(WEB));
        var next = race(() -> store.replace("chat", first.revision(), List.of(EXTERNAL)),
                () -> other.replace("chat", first.revision(), List.of()));
        assertThat(next.revision()).isEqualTo(first.revision() + 1);
        assertThat(next.tools()).isIn(List.of(EXTERNAL), List.of());
        assertThat(store.open("chat", List.of())).isEqualTo(next);
    }

    private static Selection race(Supplier<Selection> left, Supplier<Selection> right) throws Exception {
        var start = new CyclicBarrier(2);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var future = pool.submit(() -> {
                start.await(5, SECONDS);
                return left.get();
            });
            start.await(5, SECONDS);
            var result = right.get();
            assertThat(future.get(5, SECONDS)).isEqualTo(result);
            return result;
        } finally {
            pool.shutdownNow();
        }
    }
}
