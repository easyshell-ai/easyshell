package com.easyshell.server.ai.learning;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiSopTemplate;
import com.easyshell.server.ai.repository.AiSopTemplateRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class SopRetrieverTest {
    @Mock AiSopTemplateRepository repository;
    @Mock AgenticConfigService config;

    @Test
    void legacyVectorRetrievalIsDisabled() {
        var retriever = new SopRetriever(repository, config);
        assertThat(retriever.findMatchingSop("restart nginx", 1L)).isEmpty();
        verifyNoInteractions(repository, config);
    }
}
