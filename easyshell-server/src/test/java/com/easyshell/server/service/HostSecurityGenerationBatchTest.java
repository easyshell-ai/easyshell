package com.easyshell.server.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingSummaryVO;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.PageImpl;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class HostSecurityGenerationBatchTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
    private final HostIdentityService identities = new HostIdentityService(db, mock(AgentRepository.class));
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostSecurityFindingRepository findings = mock(HostSecurityFindingRepository.class);
    private final HostSecurityQueryService queries = new HostSecurityQueryService(mock(HostSecurityScanRepository.class),
            targets, findings, mock(HostSecurityObservationRepository.class), mock(HostSecurityStateEventRepository.class),
            new ObjectMapper());

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test
    void onlyLiveRequestedAgentsQualifyAndBatchingCountsDistinctIds() {
        db.update("""
                INSERT INTO agent(id,hostname,ip,status) VALUES
                ('live','live','192.0.2.1',0),('retired','retired','192.0.2.2',1),('zero','zero','192.0.2.3',1),
                ('missing','missing','192.0.2.4',1),('other','other','192.0.2.5',1)
                """);
        db.update("""
                INSERT INTO host_identity(agent_id,generation,active) VALUES
                ('live',300,1),('retired',3,0),('zero',0,1),('orphan',3,1),('other',3,1)
                """);
        var count = new HostBatchReadCount(db);
        assertThat(identities.activeGenerations(Arrays.asList(null, "", " "))).isEmpty();
        assertThat(count.reads()).isZero();
        var ids = new ArrayList<>(List.of("live", "retired", "zero", "missing", "orphan"));
        assertThat(identities.activeGenerations(ids)).isEqualTo(Map.of("live", 300L));
        assertThat(count.reads()).isOne();
        IntStream.range(5, 500).forEach(i -> ids.add("absent-" + i));
        ids.add("live");
        assertThat(identities.activeGenerations(ids)).isEqualTo(Map.of("live", 300L));
        assertThat(count.reads()).isOne();
        ids.add("other");
        assertThat(identities.activeGenerations(ids)).isEqualTo(Map.of("live", 300L, "other", 3L));
        assertThat(count.reads()).isEqualTo(2);
    }

    @Test
    void scanAndPageEachReadOnceAndCompareEveryFrozenGeneration() {
        queries.setIdentities(identities);
        db.update("INSERT INTO agent(id,hostname,ip,status) VALUES('host-0','live','192.0.2.1',0)");
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('host-0',300,1)");
        var count = new HostBatchReadCount(db);
        var scan = new HostSecurityScan();
        scan.setId(11L);
        for (int size : List.of(0, 1, 50)) {
            when(targets.findByScanId(11L)).thenReturn(IntStream.range(0, size)
                    .mapToObj(i -> new HostSecurityScanTarget(11L, "host-" + i, 300L)).toList());
            var rows = queries.scanDetail(scan, 7L).targets();
            assertThat(count.reads()).as("targets: %d", size).isEqualTo(size == 0 ? 0 : 1);
            assertThat(rows).hasSize(size);
            for (int i = 0; i < size; i++) assertThat(rows.get(i).generationCurrent()).isEqualTo(i == 0);
        }

        var page = new ArrayList<>(List.of(finding("host-0", 300L), finding("host-0", 299L),
                finding(null, 300L), finding("host-0", null), finding(" ", 300L)));
        IntStream.range(5, 200).forEach(i -> page.add(finding("host-" + i, 300L)));
        when(findings.search(isNull(), isNull(), isNull(), isNull(), isNull(), any()))
                .thenReturn(new PageImpl<>(page));
        var items = queries.findings(null, null, null, null, null, 0, 200).items();
        assertThat(count.reads()).isOne();
        assertThat(items).hasSize(200);
        assertThat(items.subList(0, 5)).extracting(HostSecurityFindingSummaryVO::generationCurrent)
                .containsExactly(true, false, null, null, false);
        assertThat(items.subList(5, 200)).allSatisfy(item -> assertThat(item.generationCurrent()).isFalse());
    }

    @Test
    void incompleteInputsSkipReadsAndDatabaseFailuresAreNotStaleResults() {
        var scan = new HostSecurityScan();
        scan.setId(11L);
        when(targets.findByScanId(11L)).thenReturn(List.of(new HostSecurityScanTarget(11L, "host", 1L)));
        assertThat(queries.scanDetail(scan, 7L).targets().get(0).generationCurrent()).isNull();
        queries.setIdentities(identities);
        when(findings.search(isNull(), isNull(), isNull(), isNull(), isNull(), any()))
                .thenReturn(new PageImpl<>(List.of(finding(null, 1L), finding("host", null))))
                .thenReturn(new PageImpl<>(List.of(finding("host", 1L))));
        db.execute("ALTER TABLE host_identity RENAME TO unavailable_identity");
        assertThat(queries.findings(null, null, null, null, null, 0, 20).items())
                .allSatisfy(item -> assertThat(item.generationCurrent()).isNull());
        assertThatThrownBy(() -> queries.findings(null, null, null, null, null, 0, 20))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> queries.scanDetail(scan, 7L)).isInstanceOf(DataAccessException.class);
    }

    private static HostSecurityFinding finding(String agentId, Long generation) {
        var finding = new HostSecurityFinding();
        finding.setAgentId(agentId);
        finding.setGeneration(generation);
        return finding;
    }
}
