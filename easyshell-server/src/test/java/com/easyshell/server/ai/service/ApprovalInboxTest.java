package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.ApprovalTaskVO;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.model.vo.TaskDetailVO.Confirmation;
import com.easyshell.server.model.vo.TaskDetailVO.SignedIntent;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.support.MigratedH2TestSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class ApprovalInboxTest extends MigratedH2TestSupport {
    @Autowired TaskRepository tasks;
    @Autowired EntityManagerFactory factory;
    @Autowired JdbcTemplate db;

    @Test void pendingIsUncappedAndOnlySignedMaterialIsShownWhileHistoryUsesASingleLimitedRead() {
        var service = mock(TaskService.class);
        var inbox = new AiExecutionService(mock(CommandRiskEngine.class), service, tasks,
                mock(AuditLogService.class), new SessionApprovalQuery(db));
        var now = LocalDateTime.now().withNano(0);
        db.batchUpdate("""
                INSERT INTO task(id,name,status,timeout_seconds,created_at,created_by,approval_status,script_content,source,risk_level)
                VALUES(?,'review',6,60,?,7,?,'unsigned','ai_auto','HIGH')
                """, IntStream.range(0, 105).mapToObj(i -> new Object[]{"item-" + i, now.plusSeconds(i),
                i == 104 ? "approved" : "pending"}).toList());
        var proof = new Confirmation("signed", "pending", null, now.plusHours(1), true, 7L, List.of(), 60, "preview",
                "ai_auto", null, new SignedIntent(null, "HIGH"));
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,created_at,created_by,approval_status)
                VALUES('other','other',6,60,?,8,'pending')
                """, now.plusDays(1));
        var mismatched = new Confirmation("other", "pending", null, now.plusHours(1), true, 8L, List.of(), 60, "private",
                "ai_auto", null, proof.intent());
        when(service.confirmationSummaries(anyCollection())).thenReturn(Map.of("item-0", proof, "item-103", mismatched));
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        assertThat(inbox.pendingApprovalCount(7)).isEqualTo(104);
        verifyNoInteractions(service);
        var pending = inbox.approvalInbox(7, "pending");
        assertThat(pending).hasSize(104);
        assertThat(pending.get(103).scriptContent()).isEqualTo("preview");
        assertThat(pending.get(103).confirmation()).isSameAs(proof);
        assertThat(pending.get(0).scriptContent()).isNull();
        assertThat(pending.get(0).confirmation()).isNull();
        assertThat(pending).allMatch(row -> row.createdBy() == 7L);
        verify(service).confirmationSummaries(pending.stream().map(ApprovalTaskVO::id).toList());
        var history = inbox.approvalInbox(7, "all");
        assertThat(history).hasSize(100);
        assertThat(history.get(0).id()).isEqualTo("item-104");
        assertThat(history.get(0).scriptContent()).isNull();
        assertThat(history.get(99).id()).isEqualTo("item-5");
        verify(service).confirmationSummaries(history.stream().map(ApprovalTaskVO::id).toList());
        when(service.confirmationSummaries(List.of("item-104"))).thenReturn(Map.of("item-104", proof));
        assertThat(inbox.approvalInbox(7, "approved")).singleElement().satisfies(row -> {
            assertThat(row.scriptContent()).isEqualTo("preview");
            assertThat(row.confirmation()).isNull();
        });
        verify(service).confirmationSummaries(List.of("item-104"));
        verifyNoMoreInteractions(service);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(4);
        assertThat(stats.getEntityLoadCount()).isZero();
    }
}
