package com.easyshell.server.ai.extension.skill;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.TextOnlyModel;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class SkillCurationService {
    private static final int MAX_REQUEST_BYTES = 8_000;
    private static final int MAX_SOURCE_BYTES = 32_000;
    private static final int MAX_DRAFT_TOKENS = 4_096;

    private final ChatModelFactory models;
    private final ObjectMapper json;
    private final SensitiveDataFilter filter;

    public SkillCurationService(ChatModelFactory models, ObjectMapper json, SensitiveDataFilter filter) {
        this.models = models;
        this.json = json;
        this.filter = filter;
    }

    public record Draft(String name, String description, String body, boolean autoDiscover) { }

    /** Explicitly sends the supplied text to the default configured AI model and returns an unsaved draft. */
    public Draft curate(String instructions, String sourceMaterial) {
        SkillDocument.requireText(instructions, MAX_REQUEST_BYTES, "SKILL_CURATION_INPUT_INVALID");
        if (instructions.isBlank()) throw SkillDocument.invalid("SKILL_CURATION_INPUT_INVALID");
        String material = sourceMaterial == null ? "" : sourceMaterial;
        SkillDocument.requireText(material, MAX_SOURCE_BYTES, "SKILL_CURATION_INPUT_INVALID");

        String output;
        try {
            ChatModel model = models.getChatModel(null);
            if (model == null) throw upstream("SKILL_CURATION_MODEL_UNAVAILABLE");
            var user = new UserMessage(json.writeValueAsString(Map.of("instructions", filter.filter(instructions),
                    "sourceMaterial", filter.filter(material))));
            output = TextOnlyModel.call(model, new Prompt(List.of(new SystemMessage(BuiltinPrompt.SKILL_DRAFT.content()), user), draftOptions(model)));
        } catch (TextOnlyModel.InvalidResponseException invalid) {
            throw upstream("SKILL_CURATION_OUTPUT_INVALID");
        } catch (RuntimeException | JsonProcessingException e) {
            throw upstream("SKILL_CURATION_MODEL_UNAVAILABLE");
        }
        try {
            SkillDocument document = SkillDocument.parse(output, null);
            return new Draft(document.name(), document.description(), document.body(), false);
        } catch (BusinessException e) {
            throw upstream("SKILL_CURATION_OUTPUT_INVALID");
        }
    }

    private static ChatOptions draftOptions(ChatModel model) {
        ChatOptions defaults = model.getDefaultOptions();
        if (defaults == null) return ToolCallingChatOptions.builder().maxTokens(MAX_DRAFT_TOKENS).build();

        if (defaults instanceof OpenAiChatOptions openAi && openAi.getMaxCompletionTokens() != null) {
            return openAi.mutate().maxCompletionTokens(Math.min(MAX_DRAFT_TOKENS, openAi.getMaxCompletionTokens())).build();
        }
        Integer configured = defaults.getMaxTokens();
        int limit = configured == null || configured <= 0 ? MAX_DRAFT_TOKENS : Math.min(MAX_DRAFT_TOKENS, configured);
        return defaults.mutate().maxTokens(limit).build();
    }

    private static BusinessException upstream(String error) {
        return new BusinessException(502, error, error);
    }
}
