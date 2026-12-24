package com.easyshell.server.ai.extension;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** Run-local provenance. Neither model arguments nor a replayed message can establish a binding. */
public final class SkillReferences {
    public static final String SOURCE = "Selected document skill";
    private static final String UNAVAILABLE = "{\"status\":\"MATERIAL_UNAVAILABLE\"}";
    private static final SensitiveDataFilter FILTER = new SensitiveDataFilter();

    static String material(String text) {
        return FILTER.textEvidence(text).text();
    }

    /** Only this identity, never the document body, may survive suspension. */
    public record Selection(Long actor, String session, String id, String path, long revision) {
        public static Selection bind(ExtensionService extensions, AiToolContext context, String id, String path) {
            var item = extensions.managedSkill(context.userId(), id);
            if (item == null || !item.enabled() || !id.equals(item.id()) || item.revision() <= 0) {
                throw new BusinessException(404, "SKILL_NOT_AVAILABLE");
            }
            return new Selection(context.userId(), context.sessionId(), id, path, item.revision());
        }

        String read(ExtensionService extensions, AiToolContext context, String file, boolean pathsOnly) {
            if (path != null && !path.equals(file) || !Objects.equals(actor, context.userId())
                    || !Objects.equals(session, context.sessionId())) {
                throw new BusinessException(404, "SKILL_NOT_AVAILABLE");
            }
            return pathsOnly ? extensions.skillPaths(actor, session, new ExtensionService.PublishedSkill(id, revision), false)
                    : extensions.useSkill(actor, id, session, revision, file);
        }

        public boolean current(ExtensionService extensions, AiToolContext context) {
            try {
                return extensions != null && context != null && Objects.equals(actor, context.userId())
                        && Objects.equals(session, context.sessionId()) && extensions.ownsSkillSession(actor, session)
                        && equals(bind(extensions, context, id, path));
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException unavailable) {
                return false;
            }
        }
    }

    private UserMessage selectedMessage;
    private Selection selected;
    private AiToolContext automaticContext;
    private List<ExtensionService.PublishedSkill> catalog;
    private final Set<String> loaded = Collections.newSetFromMap(new IdentityHashMap<>());

    public boolean hasBindings() {
        return selectedMessage != null || catalog != null;
    }

    public void clear() {
        selectedMessage = null;
        selected = null;
        automaticContext = null;
        catalog = null;
        loaded.clear();
    }

    public void selected(Selection selection, UserMessage message) {
        selected = selection;
        selectedMessage = message;
    }

    public boolean supplied(UserMessage message) {
        return selectedMessage == message;
    }

    public boolean hasSelection(Selection selection) {
        return selectedMessage != null && selected.equals(selection);
    }

    void automatic(AiToolContext context, List<ExtensionService.PublishedSkill> catalog) {
        this.automaticContext = context;
        this.catalog = catalog;
        loaded.clear();
    }

    String loaded(String text) {
        // Use a unique instance so an identical string in unbound history cannot inherit this load's authority.
        String result = new String(text);
        loaded.add(result);
        return result;
    }

    private ToolResultPart verify(ToolResultPart result) {
        if (!"loadDocumentSkill".equals(result.name())) return result;
        // Spring AI flattens parts into a new String for getResponses(). The native text part retains
        // the exact load instance, including when another result in this batch is withdrawn.
        if (result.content().size() == 1 && result.content().get(0) instanceof TextPart text
                && (loaded.contains(text.text()) || text.text() == CapabilityRegistry.RequiresBuild.RESPONSE)) return result;
        return ToolResultPart.of(new ToolResponseMessage.ToolResponse(result.id(), result.name(), UNAVAILABLE));
    }

    private boolean catalogCurrent(ExtensionService extensions, AiToolContext context) {
        try {
            // A changed catalog cannot supply a successor revision or shift a frozen page.
            return catalog != null && extensions != null && automaticContext.equals(context)
                    && extensions.publishedSkills(context.userId(), context.sessionId()).equals(catalog);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public enum CatalogState { ABSENT, CURRENT, WITHDRAWN }

    /** A description from a catalog page may have been copied into a later call. */
    public CatalogState revalidate(ExtensionService extensions, AiToolContext context, boolean allowSelected,
                                   boolean allowAutomatic, List<Message> history) {
        CatalogState state = CatalogState.ABSENT;
        if (selectedMessage != null) {
            state = allowSelected && selected.current(extensions, context) ? CatalogState.CURRENT : CatalogState.WITHDRAWN;
        } else if (catalog != null) {
            state = allowAutomatic && catalogCurrent(extensions, context) ? CatalogState.CURRENT : CatalogState.WITHDRAWN;
        }
        if (state != CatalogState.CURRENT) {
            catalog = null;
            loaded.clear();
        }
        for (int index = 0; index < history.size(); index++) {
            var message = history.get(index);
            if (message instanceof UserMessage user && SOURCE.equals(user.getMetadata().get(ContinuationPayload.REFERENCE))) {
                if (user == selectedMessage && state == CatalogState.CURRENT) continue;
                if (user == selectedMessage) selectedMessage = null;
                history.set(index, UserMessage.builder().text(UNAVAILABLE).metadata(user.getMetadata()).build());
            } else if (message instanceof ToolResponseMessage tools && tools.getResponses().stream()
                    .anyMatch(response -> "loadDocumentSkill".equals(response.name()))) {
                var results = tools.getResults();
                var checked = results.stream().map(this::verify).toList();
                if (!checked.equals(results)) {
                    history.set(index, ToolResponseMessage.builder().results(checked).build());
                }
            }
        }
        return state;
    }
}
