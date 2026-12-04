package com.easyshell.server.ai.learning;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.model.entity.AiSopTemplate;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.repository.AiSopTemplateRepository;
import com.easyshell.server.ai.service.ChatModelFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class SopExtractorTest {
    @Mock AiIterationMessageRepository iterations;
    @Mock AiChatSessionRepository sessions;
    @Mock AiSessionSummaryRepository summaries;
    @Mock AiSopTemplateRepository templates;
    @Mock ChatModelFactory factory;
    @Mock AgenticConfigService config;
    @Mock com.easyshell.server.ai.memory.AiBackgroundTasks backgroundTasks;

    private SopExtractor extractor;

    @BeforeEach
    void setUp() {
        extractor = new SopExtractor(iterations, sessions, summaries, templates, factory, config,
                new com.easyshell.server.ai.security.AiSessionAccess(sessions,
                        mock(com.easyshell.server.security.LiteUserAccess.class)),
                new com.easyshell.server.ai.security.AiLegacySessionWriter(sessions,
                        mock(com.easyshell.server.ai.repository.AiChatMessageRepository.class)), backgroundTasks);
    }

    @Test
    void automaticAndManualExtractionAreDisabled() {
        extractor.tryExtractFromSession("s1");
        extractor.extractSopPatterns();
        verifyNoInteractions(iterations, sessions, summaries, templates, factory, config, backgroundTasks);
    }
}
