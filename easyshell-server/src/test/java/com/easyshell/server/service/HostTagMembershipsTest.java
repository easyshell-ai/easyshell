package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Tag;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.impl.TagServiceImpl;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class HostTagMembershipsTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private TagRepository tags;
    private HostIdentityService identities;
    private HostTagMemberships memberships;
    private TagServiceImpl service;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(
                ";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = spy(new JdbcTemplate(source));
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tags = mock(TagRepository.class);
        identities = spy(new HostIdentityService(jdbc, mock(AgentRepository.class)));
        memberships = new HostTagMemberships(jdbc, identities, tags);
        service = new TagServiceImpl(tags, mock(AgentTagRepository.class), memberships);
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('a','host','192.0.2.10',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('a',3,TRUE)");
        insertTag(20, "alpha");
    }

    @Test
    void deleteRemovesARelationCommittedAfterDeletionStarted() throws Exception {
        var snapshot = new CountDownLatch(1);
        var attached = new CountDownLatch(1);
        var workers = Executors.newSingleThreadExecutor();
        try {
            var deletion = workers.submit(() -> tx.executeWithoutResult(status -> {
                assertThat(count("agent_tag")).isZero();
                snapshot.countDown();
                await(attached);
                assertThat(count("agent_tag")).isOne(); // READ COMMITTED sees the newly attached relation.
                service.delete(20L);
            }));
            try {
                await(snapshot);
                tx.executeWithoutResult(status -> service.addTagToAgent(20L, "a"));
                assertThat(count("agent_tag")).isOne();
            } finally {
                attached.countDown();
            }
            deletion.get(5, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        assertThat(count("tag")).isZero();
        assertThat(count("agent_tag")).isZero();
    }

    @Test
    void attachmentRejectsAChangedIdentityAfterTheOriginalGenerationWasObserved() throws Exception {
        var observed = new CountDownLatch(1);
        var rotated = new CountDownLatch(1);
        doAnswer(call -> {
            Object generation = call.callRealMethod();
            observed.countDown();
            await(rotated);
            return generation;
        }).when(identities).activeGeneration("a");
        var workers = Executors.newSingleThreadExecutor();
        try {
            var attachment = workers.submit(() -> tx.executeWithoutResult(status -> service.addTagToAgent(20L, "a")));
            try {
                await(observed);
                jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'");
            } finally {
                rotated.countDown();
            }
            assertThatThrownBy(() -> attachment.get(5, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(BusinessException.class)
                    .hasRootCauseMessage("Host identity changed while applying tags");
        } finally {
            workers.shutdownNow();
        }
        assertThat(count("agent_tag")).isZero();
    }

    @Test
    void confirmedNameMustStillMatchTheLockedTagBeforeAttachment() {
        jdbc.update("UPDATE agent SET last_heartbeat=CURRENT_TIMESTAMP WHERE id='a'");
        jdbc.update("UPDATE tag SET name='production' WHERE id=20");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.addTagToAgent(20L, "a", "alpha")))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isEqualTo("TAG_NAME_CHANGED");
                });
        assertThat(count("agent_tag")).isZero();

        tx.executeWithoutResult(status -> service.addTagToAgent(20L, "a", "production"));
        assertThat(count("agent_tag")).isOne();
    }

    @Test
    void confirmedManualAttachmentRejectsPendingAndDeletingHosts() {
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.addTagToAgent(20L, "a", "alpha")))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("TAG_HOST_CHANGED"));
        assertThat(count("agent_tag")).isZero();

        jdbc.update("UPDATE agent SET agent_version='1.0', lifecycle_state='DELETING' WHERE id='a'");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.addTagToAgent(20L, "a", "alpha")))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("TAG_HOST_CHANGED"));
        assertThat(count("agent_tag")).isZero();

        jdbc.update("UPDATE agent SET agent_version=NULL, lifecycle_state=NULL WHERE id='a'");
        tx.executeWithoutResult(status -> service.addTagToAgent(20L, "a"));
        assertThat(count("agent_tag")).isOne();
    }

    @Test
    void namedBatchLocksTheHostThenTagIdsInNumericOrder() {
        insertTag(5, "zulu");
        tx.executeWithoutResult(status ->
                assertThat(memberships.addByName("a", 3, Map.of("alpha", "#f00", "zulu", "#fff"))).isEqualTo(2));
        var order = inOrder(jdbc);
        order.verify(jdbc).query(org.mockito.ArgumentMatchers.eq(
                        "SELECT generation,active FROM host_identity WHERE agent_id=? FOR UPDATE"),
                org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Long>>any(),
                org.mockito.ArgumentMatchers.eq("a"));
        order.verify(jdbc).queryForList("SELECT name FROM tag WHERE id=? FOR UPDATE", String.class, 5L);
        order.verify(jdbc).queryForList("SELECT name FROM tag WHERE id=? FOR UPDATE", String.class, 20L);
        assertThat(count("agent_tag")).isEqualTo(2);
    }

    private void insertTag(long id, String name) {
        jdbc.update("INSERT INTO tag(id,name,color) VALUES(?,?,'#000')", id, name);
        Tag tag = new Tag();
        tag.setId(id);
        tag.setName(name);
        when(tags.findByName(name)).thenReturn(Optional.of(tag));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private static void await(CountDownLatch barrier) {
        try {
            if (!barrier.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test barrier timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
