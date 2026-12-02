plugins {
    java
    id("org.springframework.boot") version "4.1.3"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.easyshell"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

configurations {
    compileOnly {
        extendsFrom(configurations.annotationProcessor.get())
    }
}

repositories {
    mavenCentral()
}

val queryDslVersion = "5.1.0"
val springAiVersion = "2.0.3"

dependencyManagement {
    imports {
        mavenBom("org.springframework.ai:spring-ai-bom:$springAiVersion")
    }
}

dependencies {
    // Spring Boot Starters
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.springframework.boot:spring-boot-starter-websocket")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    // Boot 4 defaults to Jackson 3; the app's DTOs and injected ObjectMapper stay on
    // Jackson 2 for this upgrade (official compatibility auto-configuration).
    implementation("org.springframework.boot:spring-boot-jackson2")

    // Database
    runtimeOnly("com.mysql:mysql-connector-j")

    // Flyway（1.2.0 数据层地基）：只纳管 workflow* 五张新表，
    // 存量表仍由 ddl-auto 管理，"双主管"对冲见 WorkflowSchemaFilterProvider
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-core")
    // Flyway 10+ 起数据库支持模块化，MySQL 方言支持需要显式引入
    runtimeOnly("org.flywaydb:flyway-mysql")

    // QueryDSL
    implementation("com.querydsl:querydsl-jpa:$queryDslVersion:jakarta")
    annotationProcessor("com.querydsl:querydsl-apt:$queryDslVersion:jakarta")
    annotationProcessor("jakarta.annotation:jakarta.annotation-api")
    annotationProcessor("jakarta.persistence:jakarta.persistence-api")

    // JWT
    implementation("io.jsonwebtoken:jjwt-api:0.13.0")
    runtimeOnly("io.jsonwebtoken:jjwt-impl:0.13.0")
    runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.13.0")

    // Spring AI Provider Starters
    // Gemini 通过 OpenAI 兼容协议接入，复用 openai starter + 自定义 baseUrl
    implementation("org.springframework.ai:spring-ai-starter-model-openai")
    implementation("org.springframework.ai:spring-ai-starter-model-anthropic")
    implementation("org.springframework.ai:spring-ai-starter-model-ollama")

    // Spring AI Vector Store (Phase 3)
    implementation("org.springframework.ai:spring-ai-vector-store")

    // SSH
    implementation("com.github.mwiede:jsch:2.28.8")

    // API Docs
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.2.1")

    // Utils
    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")
    // Login throttle caches: bounded by maximumSize, so spoofed usernames/IPs cannot grow heap.
    implementation("com.github.ben-manes.caffeine:caffeine")
    implementation("cn.hutool:hutool-crypto:5.8.48")
    implementation("org.jsoup:jsoup:1.24.1")
    // Boot 4 no longer pulls YAML support into every app; DataFormatTool serializes YAML.
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    // Web fetch: the DNS resolver is part of the connection manager, so the address policy
    // is bound to the actual connection instead of a separate pre-check.
    implementation("org.apache.httpcomponents.client5:httpclient5")
    implementation("org.apache.pdfbox:pdfbox:2.0.37")
    implementation("net.objecthunter:exp4j:0.4.8")
    implementation("io.github.java-diff-utils:java-diff-utils:4.18")
    implementation("com.jayway.jsonpath:json-path:2.10.0")

    // Workflow 2.1 code 节点由独立 Sandbox 容器执行，Server JVM 不再内嵌 GraalVM。

    // Dev Tools
    developmentOnly("org.springframework.boot:spring-boot-devtools")
    annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")

    // Test
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // Boot 4 splits test slices into per-technology modules.
    testImplementation("org.springframework.boot:spring-boot-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-jdbc-test")
    testImplementation("org.springframework.security:spring-security-test")
    // Boot 4.1 manages H2 2.4.x, which removed the MySQL-compatible DATETIME alias and
    // rejects the existing CHECK constraints at insert time. Keep the 2.3 line for tests.
    testRuntimeOnly("com.h2database:h2:2.3.232")
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 集成测试（@SpringBootTest + H2 + 打桩 Redis）在共享核 CI/开发机上并行跑时，
    // 上下文启动与 awaitility 轮询会互相挤。曾经出现过连续两次全量跑里
    // WorkflowApiContractTest 的两条审批用例随机超时（单独跑必过、clean 单跑也过），
    // 是负载抖动而非代码缺陷。限制并行度并保留失败详情，把这层噪声压掉。
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)
    // Recycle workers before cached Spring contexts and H2's dynamically compiled
    // migration triggers exhaust the test JVM during the full suite.
    maxHeapSize = "1g"
    forkEvery = 20
    // H2 2.3 compiles Java migration triggers in-process, and its javac file manager
    // scans the entire test runtime classpath (including large provider SDK jars) for
    // every trigger. Use the external javac process instead so migration tests stay
    // minutes, not hours, on a full run.
    systemProperty("h2.javaSystemCompiler", "true")
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showStandardStreams = true
    }
}
