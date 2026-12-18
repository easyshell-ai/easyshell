package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.config.PromptSettings;
import org.springframework.ai.chat.messages.SystemMessage;

import java.util.ArrayList;
import java.util.List;

/** The same assembly writes the model message and its ordered provenance. */
final class InstructionSet {
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder safe = new StringBuilder();
    private final List<Source> sources = new ArrayList<>();

    enum Visibility { INCLUDED, WITHHELD }
    record Source(String module, String id, Integer version, String sha256, Visibility visibility) {}
    record Snapshot(List<Source> sources, String sha256, String content, String redactedSha256) {}

    void add(BuiltinPrompt prompt) {
        add(prompt, prompt.content());
    }

    void add(BuiltinPrompt prompt, String rendered) {
        append(prompt, rendered, "\n\n");
    }

    private void append(BuiltinPrompt prompt, String rendered, String separator) {
        var definition = prompt.definition();
        append(definition.module(), definition.id(), definition.version(), definition.sha256(), rendered, separator,
                rendered.equals(definition.content()));
    }

    void custom(String id, String value) {
        append("custom", id, null, RequestEvidence.digest(value), value, "\n\n", false);
    }

    void agent(String key, String value, BuiltinPrompt role) {
        if (role == null || !(role.content() + " " + BuiltinPrompt.AGENT_SAFETY.content()).equals(value)) {
            custom("agent:" + key, value);
        } else {
            add(role);
            append(BuiltinPrompt.AGENT_SAFETY, BuiltinPrompt.AGENT_SAFETY.content(), " ");
        }
    }

    void child() { append(BuiltinPrompt.CHILD, BuiltinPrompt.CHILD.content(), "\n"); }

    private void append(String module, String id, Integer version, String digest, String value, String separator,
                        boolean shipped) {
        if (!sources.isEmpty()) {
            text.append(separator);
            safe.append(separator);
        }
        boolean included = shipped || value.equals(PromptSettings.safeText(value));
        sources.add(new Source(module, id, version, digest, included ? Visibility.INCLUDED : Visibility.WITHHELD));
        text.append(value);
        safe.append(included ? value : "***");
    }

    SystemMessage assemble(OrchestratorRequest request) {
        String actual = text.toString();
        var message = new SystemMessage(actual);
        String visible = safe.toString();
        request.getInstructions().put(message, new Snapshot(List.copyOf(sources), RequestEvidence.digest(actual), visible,
                sources.stream().anyMatch(s -> s.visibility() == Visibility.WITHHELD) ? RequestEvidence.digest(visible) : null));
        return message;
    }
}
