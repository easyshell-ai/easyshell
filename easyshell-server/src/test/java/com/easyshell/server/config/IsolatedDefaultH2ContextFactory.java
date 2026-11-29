package com.easyshell.server.config;

import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;
import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.core.env.MapPropertySource;
import java.util.List;
import java.util.Map;

/** Cached Spring contexts must not act as competing servers against the default test database. */
public final class IsolatedDefaultH2ContextFactory implements ContextCustomizerFactory {
    @Override public ContextCustomizer createContextCustomizer(Class<?> testClass,List<ContextConfigurationAttributes> attributes){
        return new Isolation(testClass.getName());
    }
    private record Isolation(String testClass) implements ContextCustomizer {
        @Override public void customizeContext(org.springframework.context.ConfigurableApplicationContext context,
                                               org.springframework.test.context.MergedContextConfiguration configuration){
            String url=context.getEnvironment().getProperty("spring.datasource.url","");
            if(url.startsWith("jdbc:h2:mem:testdb;")){
                String unique="jdbc:h2:mem:context_"+java.util.UUID.randomUUID()+url.substring("jdbc:h2:mem:testdb".length());
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated-default-h2",Map.of("spring.datasource.url",unique)));
            }
        }
    }
}
