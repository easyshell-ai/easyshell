package com.easyshell.server.ai.config;

import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class AgenticConfigService {

    private static final long CACHE_TTL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    private final SystemConfigRepository systemConfigRepository;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, CachedValue> cache = new ConcurrentHashMap<>();

    private record CachedValue(Optional<String> value, long loadedAtNanos) { }

    private Optional<String> raw(String key) {
        CachedValue cached = cache.get(key);
        long now = System.nanoTime();
        if (cached != null && now - cached.loadedAtNanos() < CACHE_TTL_NANOS) {
            return cached.value();
        }
        Optional<String> value = systemConfigRepository.findByConfigKey(key)
                .filter(row -> !PromptSettings.BASE.equals(key) || PromptSettings.activeBase(row))
                .map(SystemConfig::getConfigValue);
        cache.put(key, new CachedValue(value, now));
        return value;
    }

    public void invalidate(String key) {
        cache.remove(key);
    }

    public void invalidateAll() {
        cache.clear();
    }

    public String get(String key, String defaultValue) {
        return raw(key).orElse(defaultValue);
    }

    public int getInt(String key, int defaultValue) {
        return raw(key).map(value -> {
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                log.warn("Invalid int value for config key '{}': '{}', using default: {}",
                        key, value, defaultValue);
                return defaultValue;
            }
        }).orElse(defaultValue);
    }

    public double getDouble(String key, double defaultValue) {
        return raw(key).map(value -> {
            try {
                return Double.parseDouble(value.trim());
            } catch (NumberFormatException e) {
                log.warn("Invalid double value for config key '{}': '{}', using default: {}",
                        key, value, defaultValue);
                return defaultValue;
            }
        }).orElse(defaultValue);
    }

    /** Recognizes: "true", "1", "yes", "on" (case-insensitive) as true. */
    public boolean getBoolean(String key, boolean defaultValue) {
        return raw(key).map(value -> {
            String val = value.trim().toLowerCase();
            return "true".equals(val) || "1".equals(val)
                    || "yes".equals(val) || "on".equals(val);
        }).orElse(defaultValue);
    }

    /** Parses stored value as JSON array, e.g. ["rm", "mkfs", "dd"] */
    public Set<String> getStringSet(String key, Set<String> defaultValue) {
        return raw(key).map(raw -> {
            String value = raw.trim();
            if (value.isEmpty() || "[]".equals(value)) {
                return defaultValue;
            }
            try {
                List<String> list = objectMapper.readValue(value, new TypeReference<>() {});
                return new LinkedHashSet<>(list);
            } catch (Exception e) {
                log.warn("Invalid JSON array for config key '{}': '{}', using default", key, value);
                return defaultValue;
            }
        }).orElse(defaultValue);
    }

    /** Parses stored value as JSON array, e.g. ["rm -rf /", "mkfs"] */
    public List<String> getStringList(String key, List<String> defaultValue) {
        return raw(key).map(raw -> {
            String value = raw.trim();
            if (value.isEmpty() || "[]".equals(value)) {
                return defaultValue;
            }
            try {
                return objectMapper.readValue(value, new TypeReference<List<String>>() {});
            } catch (Exception e) {
                log.warn("Invalid JSON array for config key '{}': '{}', using default", key, value);
                return defaultValue;
            }
        }).orElse(defaultValue);
    }

    public long getLong(String key, long defaultValue) {
        return raw(key).map(value -> {
            try {
                return Long.parseLong(value.trim());
            } catch (NumberFormatException e) {
                log.warn("Invalid long value for config key '{}': '{}', using default: {}",
                        key, value, defaultValue);
                return defaultValue;
            }
        }).orElse(defaultValue);
    }
}
