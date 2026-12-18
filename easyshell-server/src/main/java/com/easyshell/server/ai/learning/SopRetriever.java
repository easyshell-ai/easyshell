package com.easyshell.server.ai.learning;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiSopTemplate;
import com.easyshell.server.ai.repository.AiSopTemplateRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class SopRetriever {

    private final AiSopTemplateRepository sopTemplateRepository;
    private final AgenticConfigService configService;

    @Autowired(required = false)
    @Lazy
    private VectorStore vectorStore;

    public Optional<AiSopTemplate> findMatchingSop(String userMessage, Long userId) {
        // Legacy SOP vectors are no longer a runtime source. A reviewed Skill or Knowledge
        // entry is selected through its own authorization and retrieval path.
        return Optional.empty();
    }
}
