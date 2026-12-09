package com.easyshell.server.service.inventory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Wire format for the exact version-one built-in inventory task. */
public final class HostInventoryProbe {
    public static final String EVIDENCE_REF = "builtin:host-inventory-v1";
    public static final String SCRIPT = loadScript();
    public static final int TIMEOUT_SECONDS = 45;
    static final int MAX_OUTPUT_BYTES = 650_000;
    private static final int MAX_SECTION_BYTES = 72_000;
    private static final int MAX_ROWS = 1_200;

    public enum Source { OS, DPKG, RPM, APK, PACMAN, SYSTEMD, PROCESS, DOCKER, PODMAN }
    public enum State { COMPLETE, LIMITED, UNSUPPORTED, FAILED }

    public record Item(String name, String version, String detail) {}
    public record Section(Source source, State state, List<Item> items) {}

    private HostInventoryProbe() {}

    static List<Section> parse(String output) {
        if (output == null || output.length() > MAX_OUTPUT_BYTES
                || output.getBytes(StandardCharsets.UTF_8).length > MAX_OUTPUT_BYTES) throw invalidFrame();
        // The Agent drops the final newline; local fixture output may include it.
        String frame = output.endsWith("\n") ? output.substring(0, output.length() - 1) : output;
        String[] lines = frame.split("\n", -1);
        int end = lines.length - 1;
        if (!lines[0].equals("EASYSHELL_HOST_INVENTORY|1")
                || !lines[end].equals("EASYSHELL_HOST_INVENTORY_END|1")) throw invalidFrame();

        int line = 1;
        List<Section> sections = new ArrayList<>();
        for (var source : Source.values()) {
            if (line >= end || !lines[line++].equals("SECTION|" + source)) throw invalidFrame();
            var items = new ArrayList<Item>();
            var distinct = new HashSet<Item>();
            int bytes = 0;
            while (line < end && lines[line].startsWith("ITEM|")) {
                String row = lines[line++];
                bytes += row.getBytes(StandardCharsets.UTF_8).length + 1;
                if (items.size() == MAX_ROWS || bytes > MAX_SECTION_BYTES) throw invalidFrame();
                String[] fields = row.split("\\|", -1);
                if (fields.length != 4 || !validField(fields[1], 160) || fields[1].isBlank()
                        || !validField(fields[2], 192) || !validField(fields[3], 160)) throw invalidFrame();
                var item = new Item(fields[1], optional(fields[2]), optional(fields[3]));
                if (!validItem(source, item) || !distinct.add(item)) throw invalidFrame();
                items.add(item);
            }
            if (line >= end) throw invalidFrame();
            String[] footer = lines[line++].split("\\|", -1);
            if (footer.length != 4 || !"END".equals(footer[0]) || !source.name().equals(footer[1])
                    || !Integer.toString(items.size()).equals(footer[3])) throw invalidFrame();
            State state = State.valueOf(footer[2]);
            if ((!items.isEmpty() && (state == State.FAILED || state == State.UNSUPPORTED))
                    || (source == Source.OS && (items.size() > 1 || (state == State.COMPLETE && items.isEmpty())))) {
                throw invalidFrame();
            }
            sections.add(new Section(source, state, List.copyOf(items)));
        }
        if (line != end) throw invalidFrame();
        return List.copyOf(sections);
    }

    private static boolean validItem(Source source, Item item) {
        return switch (source) {
            case OS -> item.name().matches("[a-zA-Z0-9._-]+") && item.detail() == null
                    && (item.version() == null || item.version().matches("[a-zA-Z0-9._-]+"));
            case DPKG, RPM, APK, DOCKER, PODMAN -> item.version() != null && item.detail() != null;
            case PACMAN -> item.version() != null && item.detail() == null;
            case SYSTEMD -> item.version() == null && item.detail() != null;
            case PROCESS -> item.version() == null && item.detail() != null && item.detail().matches("[1-9][0-9]{0,9}");
        };
    }

    private static boolean validField(String value, int maxBytes) {
        return value.getBytes(StandardCharsets.UTF_8).length <= maxBytes
                && value.codePoints().noneMatch(code -> Character.isISOControl(code)
                    || Character.getType(code) == Character.FORMAT || code == 0xfffd)
                && !value.contains("***");
    }

    private static String optional(String value) {
        return value.isEmpty() ? null : value;
    }

    private static IllegalArgumentException invalidFrame() {
        return new IllegalArgumentException("Invalid host inventory frame");
    }

    private static String loadScript() {
        try (var input = HostInventoryProbe.class.getResourceAsStream("/inventory/host-inventory-v1.sh")) {
            if (input == null) throw new IllegalStateException("Missing built-in host inventory probe");
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load built-in host inventory probe", failure);
        }
    }
}
