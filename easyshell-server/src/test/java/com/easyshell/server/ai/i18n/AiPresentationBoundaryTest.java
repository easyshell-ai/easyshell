package com.easyshell.server.ai.i18n;

import com.easyshell.server.config.I18nConfig;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class AiPresentationBoundaryTest {
    @Test void aiInterfaceTranslationsBelongToWebOnly() throws IOException {
        var resources = new PathMatchingResourcePatternResolver();
        assertThat(resources.getResources("classpath*:messages/ai*.properties")).isEmpty();
        var source = (ResourceBundleMessageSource) new I18nConfig().messageSource();
        assertThat(source.getBasenameSet()).doesNotContain("messages/ai");
    }
}
