package com.easyshell.server.ai.i18n;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class AiMessageBundleParityTest {

    private static final List<String> BUNDLES = List.of(
            "ai_en", "ai_zh_CN", "ai_zh_TW", "ai_ja", "ai_ko",
            "ai_de", "ai_fr", "ai_es", "ai_pt_BR", "ai_ru");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\d+)}");

    @Test
    void everyAiThinkingBundleHasTheSameKeysAndPlaceholders() throws Exception {
        Properties english = load("ai_en");
        Set<String> englishKeys = english.stringPropertyNames();
        for (String bundle : BUNDLES) {
            Properties properties = load(bundle);
            assertThat(properties.stringPropertyNames())
                    .as("%s keys", bundle)
                    .isEqualTo(englishKeys);
            for (String key : englishKeys) {
                assertThat(placeholders(properties.getProperty(key)))
                        .as("%s %s placeholders", bundle, key)
                        .isEqualTo(placeholders(english.getProperty(key)));
            }
        }
    }

    private static Properties load(String name) throws Exception {
        Properties properties = new Properties();
        try (InputStreamReader reader = new InputStreamReader(
                new ClassPathResource("messages/" + name + ".properties").getInputStream(),
                StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }

    private static List<String> placeholders(String value) {
        Matcher matcher = PLACEHOLDER.matcher(value == null ? "" : value);
        List<String> result = new ArrayList<>();
        while (matcher.find()) result.add(matcher.group(1));
        Collections.sort(result);
        return result;
    }
}
