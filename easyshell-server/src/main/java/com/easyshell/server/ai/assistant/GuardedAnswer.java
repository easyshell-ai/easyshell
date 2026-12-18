package com.easyshell.server.ai.assistant;

import java.util.List;

/** Only revalidated model text belongs in the assistant body. Facts are display-only. */
public sealed interface GuardedAnswer {
    record Text(String content) implements GuardedAnswer {}

    record Facts(List<Section> sections) implements GuardedAnswer {
        public Facts {
            sections = List.copyOf(sections);
        }

        public static Facts notice(String code) {
            return new Facts(List.of(Section.notice(code)));
        }
    }

    record Section(List<Fact> header, List<List<Fact>> rows) {
        public Section {
            header = List.copyOf(header);
            rows = rows.stream().map(List::copyOf).toList();
        }

        static Section notice(String code) {
            return new Section(List.of(new Fact(code, List.of())), List.of());
        }
    }

    record Fact(String code, List<Field> fields) {
        public Fact {
            fields = List.copyOf(fields);
        }
    }

    /** Decimal strings also preserve identifiers beyond JavaScript's safe integer range. */
    record Field(Kind kind, String value) {
        public enum Kind { VALUE, DOMAIN, MISSING, UNKNOWN }
    }
}
