package com.easyshell.server.ai.extension.skill;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.easyshell.server.ai.extension.skill.SkillDocument.invalid;

/** Reads document snapshots for explicit review. Does not install, execute or invoke models. */
@Service
public class SkillImportService {
    private static final String DOCUMENT = "SKILL.md";
    private static final String INDEX = "index.json";
    private static final int MAX_INDEX_BYTES = 192_000;
    private static final int MAX_CATALOG_ENTRIES = 128;
    private static final int MAX_MANIFEST_FILES = 128;
    private static final long PREVIEW_BUDGET = TimeUnit.SECONDS.toNanos(16);
    private static final String TEXT = "text/markdown, text/plain, application/octet-stream";
    private static final Pattern HOST = Pattern.compile("(?i)[a-z0-9-]+(?:\\.[a-z0-9-]+)+");
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(12).build())
            .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final SkillSourceReader reader;

    SkillImportService(SkillSourceReader reader) {
        this.reader = reader;
    }

    /** Files are supporting UTF-8 documents keyed by their relative path; the entry Markdown is in body. */
    public record Snapshot(String name, String description, String body, Map<String, String> files,
                           String version, String source, boolean autoDiscover) {
        public Snapshot {
            files = Collections.unmodifiableMap(new LinkedHashMap<>(files));
        }
    }

    public record CatalogEntry(String name, String version) { }

    /** A multi-entry catalog requires selectedSkill; other sources accept an optional matching ID. */
    public Snapshot preview(String url, String selectedSkill) {
        URI source = sourceUri(url);
        String selected = selectedSkill == null || selectedSkill.isBlank() ? null : selectedSkill.strip();
        if (selected != null && !SkillDocument.validName(selected)) throw invalid("SKILL_NAME_INVALID");
        long deadline = System.nanoTime() + PREVIEW_BUDGET;
        String host = source.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("github.com") || host.equals("raw.githubusercontent.com")) {
            Snapshot snapshot = new GitHubSkillSource(reader, deadline).preview(source);
            requireSelected(snapshot, selected);
            return snapshot;
        }
        if (source.getPath().endsWith("/" + DOCUMENT)) {
            byte[] entry = reader.read(source, source, TEXT, SkillDocument.MAX_DOCUMENT_BYTES, deadline);
            Snapshot snapshot = snapshot(SkillDocument.parse(SkillDocument.decode(entry), null), Map.of(), null, source);
            requireSelected(snapshot, selected);
            return snapshot;
        }
        return catalogPreview(catalogBase(source), selected, deadline);
    }

    /** Lists IDs and version labels without reading any Skill content. */
    public List<CatalogEntry> listCatalog(String url) {
        URI base = catalogBase(sourceUri(url));
        return catalog(base, System.nanoTime() + PREVIEW_BUDGET).values().stream().map(ManifestEntry::entry).toList();
    }

    private Snapshot catalogPreview(URI base, String selected, long deadline) {
        Map<String, ManifestEntry> entries = catalog(base, deadline);
        if (selected == null && entries.size() > 1) throw invalid("SKILL_CATALOG_SELECTION_REQUIRED");
        ManifestEntry manifest = selected == null ? entries.values().iterator().next() : entries.get(selected);
        if (manifest == null) throw invalid("SKILL_CATALOG_ENTRY_NOT_FOUND");

        URI directory = base.resolve(manifest.entry().name() + "/");
        byte[] entry = reader.read(base, directory.resolve(manifest.document()), TEXT,
                SkillDocument.MAX_DOCUMENT_BYTES, deadline);
        SkillDocument document = SkillDocument.parse(SkillDocument.decode(entry), manifest.entry().name(), true);
        int remaining = SkillDocument.MAX_SNAPSHOT_BYTES - entry.length;
        Map<String, String> files = new LinkedHashMap<>();
        for (String file : manifest.resources()) {
            byte[] resource = reader.read(base, directory.resolve(file), TEXT, resourceLimit(remaining), deadline);
            remaining -= resource.length;
            files.put(file, SkillDocument.decode(resource));
        }
        return snapshot(document, files, manifest.entry().version(), base);
    }

    private Map<String, ManifestEntry> catalog(URI base, long deadline) {
        byte[] bytes = reader.read(base, base.resolve(INDEX), "application/json", MAX_INDEX_BYTES, deadline);
        JsonNode skills = json(bytes, "SKILL_CATALOG_INVALID").path("skills");
        if (!skills.isArray() || skills.isEmpty() || skills.size() > MAX_CATALOG_ENTRIES) {
            throw invalid("SKILL_CATALOG_INVALID");
        }
        Map<String, ManifestEntry> entries = new LinkedHashMap<>();
        for (JsonNode node : skills) {
            String name = node.path("name").textValue();
            String version = node.path("version").textValue();
            JsonNode files = node.path("files");
            if (!SkillDocument.validName(name) || version == null || !files.isArray() || files.isEmpty()
                    || files.size() > MAX_MANIFEST_FILES) throw invalid("SKILL_CATALOG_INVALID");
            var manifest = manifest(new CatalogEntry(name, SkillDocument.version(version)), files);
            if (entries.putIfAbsent(name, manifest) != null) throw invalid("SKILL_CATALOG_INVALID");
        }
        return entries;
    }

    private static ManifestEntry manifest(CatalogEntry entry, JsonNode files) {
        var seen = new HashSet<String>();
        List<String> resources = new ArrayList<>();
        String document = null;
        for (JsonNode item : files) {
            String file = item.textValue();
            if (!SkillDocument.safeRelativePath(file) || !seen.add(file.toLowerCase(Locale.ROOT))) {
                throw invalid("SKILL_RESOURCE_PATH_INVALID");
            }
            if (file.equals(DOCUMENT) || file.equals(entry.name() + ".md")) {
                if (document != null) throw invalid("SKILL_CATALOG_INVALID");
                document = file;
            } else if (SkillDocument.documentResource(file)) {
                resources.add(file);
            }
        }
        if (document == null) throw invalid("SKILL_CATALOG_INVALID");
        if (resources.size() > SkillDocument.MAX_RESOURCES) throw invalid("SKILL_IMPORT_TOO_LARGE");
        return new ManifestEntry(entry, document, List.copyOf(resources));
    }

    private record ManifestEntry(CatalogEntry entry, String document, List<String> resources) { }

    static Snapshot snapshot(SkillDocument document, Map<String, String> files, String version, URI source) {
        return new Snapshot(document.name(), document.description(), document.body(), files,
                version == null ? document.version() : version, source.toASCIIString(), document.autoDiscover());
    }

    private static void requireSelected(Snapshot snapshot, String selected) {
        if (selected != null && !snapshot.name().equals(selected)) throw invalid("SKILL_NAME_INVALID");
    }

    static int resourceLimit(int remaining) {
        if (remaining <= 0) throw invalid("SKILL_IMPORT_TOO_LARGE");
        return Math.min(SkillDocument.MAX_RESOURCE_BYTES, remaining);
    }

    static JsonNode json(byte[] bytes, String error) {
        try {
            JsonNode value = JSON.readTree(SkillDocument.decode(bytes));
            if (value != null && value.isObject()) return value;
        } catch (IOException ignored) {
            // Return a stable error without surfacing raw upstream data.
        }
        throw invalid(error);
    }

    private static URI catalogBase(URI source) {
        String path = source.getPath();
        if (path.endsWith("/" + INDEX)) return source.resolve("./");
        if (path.isEmpty() || path.endsWith("/")) return source.resolve(path.isEmpty() ? "/" : "./");
        if (path.endsWith(".md") || path.endsWith(".json")) throw invalid("SKILL_SOURCE_URL_INVALID");
        return URI.create(source.toASCIIString() + "/");
    }

    private static URI sourceUri(String url) {
        if (url == null || url.length() > 2048) throw invalid("SKILL_SOURCE_URL_INVALID");
        URI source;
        try {
            source = URI.create(url.strip());
        } catch (IllegalArgumentException e) {
            throw invalid("SKILL_SOURCE_URL_INVALID");
        }
        if (!"https".equalsIgnoreCase(source.getScheme()) || source.getHost() == null
                || !HOST.matcher(source.getHost()).matches() || source.getRawUserInfo() != null
                || source.getRawQuery() != null || source.getRawFragment() != null
                || !validAuthority(source)) {
            throw invalid("SKILL_SOURCE_URL_INVALID");
        }
        String path = source.getRawPath();
        if (!path.isEmpty() && !path.equals("/")) {
            // Source roots can be deeper than individual resource names (for example a GitHub commit URL).
            String[] parts = path.substring(1, path.endsWith("/") ? path.length() - 1 : path.length()).split("/", -1);
            for (String part : parts) {
                if (!SkillDocument.safeRelativePath(part)) throw invalid("SKILL_SOURCE_URL_INVALID");
            }
        }
        return source;
    }

    private static boolean validAuthority(URI source) {
        return source.getRawAuthority().equalsIgnoreCase(source.getHost())
                || source.getRawAuthority().equalsIgnoreCase(source.getHost() + ":443");
    }
}
