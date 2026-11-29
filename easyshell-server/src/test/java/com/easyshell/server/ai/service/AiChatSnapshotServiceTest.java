package com.easyshell.server.ai.service;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiChatSnapshotServiceTest {
    @ParameterizedTest
    @CsvSource({"normal-chat,false", "manual-investigation,true", "scan_5_7,true"})
    void classifiesSessionsFromPersistedInvestigationLinks(String sessionId, boolean investigation) {
        var scans = mock(HostSecurityScanRepository.class);
        var service = new AiChatSnapshotService(mock(AiChatSessionRepository.class),
                mock(AiChatQuestionService.class), mock(ChatWorkStateService.class),
                mock(AiExecutionService.class), scans);
        when(scans.existsByAiSessionIdIn(Set.of(sessionId))).thenReturn(investigation);

        assertThat(service.snapshot(sessionId, 7L).securityInvestigation()).isEqualTo(investigation);
    }
}
