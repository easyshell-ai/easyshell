package com.easyshell.server.support;

import org.springframework.test.context.DynamicPropertyRegistry;

/** Each HTTP lifecycle suite gets a fresh template clone or its own disposable loopback schema. */
public enum AiLifecycleDatabase {
    CHAT("easyshell_chat_proof_[a-f0-9]{12}", "chat_proof"),
    OPS("easyshell_ops_test(?:_[a-z0-9]+)?", "root"),
    SCAN("easyshell_scan_proof_[a-f0-9]{12}", "scan_proof");

    private final String schema;
    private final String user;

    AiLifecycleDatabase(String schema, String user) {
        this.schema = schema;
        this.user = user;
    }

    public void configure(DynamicPropertyRegistry registry) {
        String prefix = "EASYSHELL_" + name() + "_PROOF_MYSQL_";
        String mysql = System.getenv(prefix + "URL");
        if (mysql == null) {
            String url = TemplateH2Database.newUrl();
            registry.add("spring.datasource.url", () -> url);
            return;
        }
        if (!mysql.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]{2,5}/" + schema
                + "\\?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC")) {
            throw new IllegalArgumentException("An isolated loopback database is required for " + name());
        }
        registry.add("spring.datasource.url", () -> mysql);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> System.getenv(prefix + "PASSWORD"));
        registry.add("spring.flyway.locations", () -> "classpath:db/finalmigration");
        registry.add("spring.jpa.mapping-resources", () -> "db/final-schema/chat-orm.xml");
    }
}
