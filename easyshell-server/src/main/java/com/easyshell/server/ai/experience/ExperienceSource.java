package com.easyshell.server.ai.experience;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.knowledge.KnowledgeSource;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Site-readable projections only. A private summary or a vector hit is never a publication. */
@Component
@RequiredArgsConstructor
public class ExperienceSource implements KnowledgeSource {
    private static final Pattern REF = Pattern.compile("experience:(chat|repair):([1-9][0-9]{0,18}):[0-9a-f]{64}");
    private final LiteUserAccess users;
    private final AgenticConfigService config;
    private final RepairExperienceReader repairs;
    private final ChatLessonReader chats;

    @Override
    public String kind() { return "experience"; }

    private record Match(ExperienceBlock block, int score) {}

    @Override
    @Transactional(readOnly = true, timeout = 5)
    public List<Map<String, Object>> search(Long actor, String query, int limit, String connectorId) {
        users.requireActive(actor);
        if (connectorId != null || query == null || query.isBlank() || limit <= 0) return List.of();
        var terms = new Keywords(query);
        var best = new PriorityQueue<>(Comparator.comparingInt(Match::score)
                .thenComparing(m -> m.block().ref()));
        Consumer<ExperienceBlock> consider = block -> {
            int score = terms.score(block.title(), block.content());
            if (score == 0) return;
            best.add(new Match(block, score));
            if (best.size() > Math.min(limit, 100)) best.remove();
        };
        repairs.visit(null, consider);
        if (config.getBoolean("ai.memory.enabled", true)) chats.visit(null, consider);
        return best.stream().sorted(best.comparator().reversed()).map(m -> m.block().hit()).toList();
    }

    @Override
    @Transactional(readOnly = true, timeout = 5)
    public boolean permitsReuse(Long actor, String blockRef, String connectorId) {
        return blockRef.equals(read(actor, blockRef, "CURRENT", null, connectorId).get("blockRef"));
    }

    @Override
    @Transactional(readOnly = true, timeout = 5)
    public Map<String, Object> read(Long actor, String blockRef, String direction, String cursor, String connectorId) {
        users.requireActive(actor);
        var ref = REF.matcher(blockRef == null ? "" : blockRef);
        if (connectorId != null || !ref.matches() || (direction != null && !"CURRENT".equals(direction))) {
            throw unavailable();
        }
        long id;
        try {
            id = Long.parseLong(ref.group(2));
        } catch (NumberFormatException invalid) {
            throw unavailable();
        }
        var current = new ArrayList<ExperienceBlock>(1);
        if ("repair".equals(ref.group(1))) repairs.visit(id, current::add);
        else if (config.getBoolean("ai.memory.enabled", true)) chats.visit(id, current::add);
        if (current.size() != 1 || !current.get(0).ref().equals(blockRef)) throw unavailable();
        return current.get(0).read(cursor);
    }

    private static BusinessException unavailable() {
        return new BusinessException(404, "EXPERIENCE_NOT_FOUND", "Experience is unavailable or has changed");
    }

    static final class Keywords {
        private static final Pattern WORD = Pattern.compile(
                "[\\p{IsHan}]+|/?[a-z0-9_]+(?:[.:@/_-]+[a-z0-9_]+)*|[\\p{L}\\p{N}]{2,}");
        private static final Set<String> COMMON = Set.of("the", "this", "how", "is", "in", "to", "of", "and", "on",
                "do", "for", "with", "what", "怎么", "如何", "请问", "一下", "问题", "查找", "帮我");
        private final String phrase;
        private final Set<String> tokens = new LinkedHashSet<>();
        private final List<Pattern> identifiers;

        Keywords(String query) {
            phrase = normalize(query).strip();
            var words = WORD.matcher(phrase);
            while (words.find() && tokens.size() < 32) {
                var term = words.group();
                if (term.length() < 2 || COMMON.contains(term)) continue;
                tokens.add(term);
                if (Character.UnicodeScript.of(term.codePointAt(0)) == Character.UnicodeScript.HAN) {
                    int[] points = term.codePoints().limit(24).toArray();
                    for (int i = 1; i < points.length; i++) {
                        String pair = new String(points, i - 1, 2);
                        if (!COMMON.contains(pair)) tokens.add(pair);
                    }
                }
            }
            identifiers = tokens.stream().filter(term -> term.chars().anyMatch(Character::isDigit))
                    .map(term -> Pattern.compile("(?<![a-z0-9_])" + Pattern.quote(term) + "(?![a-z0-9_])"))
                    .toList();
            for (var pair : List.of(List.of("网关", "gateway"), List.of("上游", "upstream"),
                    List.of("修复", "repair"), List.of("调查", "investigation"), List.of("复测", "retest"))) {
                if (pair.stream().anyMatch(tokens::contains)) tokens.addAll(pair);
            }
        }

        int score(String title, String content) {
            String heading = normalize(title), body = normalize(content);
            if (identifiers.stream().anyMatch(exact -> !exact.matcher(body).find())) return 0;
            int score = !phrase.isEmpty() && body.contains(phrase) ? 20 : 0;
            for (String term : tokens) {
                if (heading.contains(term)) score += 6;
                if (body.contains(term)) score++;
            }
            return score;
        }

        private static String normalize(String value) {
            return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        }
    }
}
