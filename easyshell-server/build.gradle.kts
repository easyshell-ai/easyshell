import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64

plugins {
    java
    id("org.springframework.boot") version "4.2.1"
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
val springAiVersion = "2.1.1"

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
    implementation("com.mysql:mysql-connector-j")

    // Flyway 1.2.0 initially managed the five new workflow tables only.
    // See WorkflowSchemaFilterProvider for how Hibernate and Flyway ownership is separated.
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-core")
    // Flyway 10+ requires a separate module for MySQL support.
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
    // Gemini uses the OpenAI starter with a custom base URL for its compatible API.
    implementation("org.springframework.ai:spring-ai-starter-model-openai")
    implementation("org.springframework.ai:spring-ai-starter-model-anthropic")
    implementation("org.springframework.ai:spring-ai-starter-model-ollama")

    // Spring AI Vector Store (Phase 3)
    implementation("org.springframework.ai:spring-ai-vector-store")

    // SSH
    implementation("com.github.mwiede:jsch:2.28.10")

    // API Docs
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.1")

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
    implementation("net.objecthunter:exp4j:0.5.1")
    implementation("io.github.java-diff-utils:java-diff-utils:4.18")
    implementation("com.jayway.jsonpath:json-path:2.10.0")

    // Since Workflow 2.1, code nodes run in a separate sandbox container instead of embedded GraalVM.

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
    testRuntimeOnly("com.h2database:h2:2.6.260")
}

// Keep templates across recycled JVMs, but never reuse a schema from a previous build.
abstract class H2Templates : BuildService<BuildServiceParameters.None>, AutoCloseable {
    val directory = Files.createTempDirectory("easyshell-h2-templates-").toFile()

    override fun close() {
        check(directory.deleteRecursively()) { "Cannot remove $directory" }
    }
}

val templates = gradle.sharedServices.registerIfAbsent("h2Templates", H2Templates::class) {}

tasks.withType<Test> {
    usesService(templates)
    useJUnitPlatform()
    // Tests bypass the application entry point. Give JDBC and JPA the same storage clock as production.
    systemProperty("user.timezone", "GMT" + (System.getenv("EASYSHELL_STORAGE_OFFSET") ?: "+00:00"))
    // On shared CPUs, Spring context startup competes with Awaitility polling.
    // Approval cases in WorkflowApiContractTest have timed out in full runs while passing alone.
    // Limit parallelism and retain failure details to make those timeouts easier to diagnose.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)
    // Recycle workers before cached Spring contexts and H2's dynamically compiled
    // migration triggers exhaust the test JVM during the full suite.
    maxHeapSize = "1g"
    forkEvery = 20
    // Short-lived test workers spend more time optimizing Spring startup than reusing it.
    // Leave the opt-in latency benchmark on the production JVM compilation policy.
    if (System.getenv("EASYSHELL_CHAT_DELIVERY_PERF") != "1") {
        // JDK 17 defaults to 48 MiB with C1 alone, which can starve method-handle intrinsics.
        jvmArgs("-XX:TieredStopAtLevel=1", "-XX:ReservedCodeCacheSize=128m")
    }
    // H2 creates a fresh JDK compiler file manager for every inline trigger. Only
    // javac needs this smaller lookup path; the test runtime keeps its full classpath.
    systemProperty("h2.javaSystemCompiler", "true")
    val triggerClasspath = sourceSets.main.get().output.classesDirs + classpath.filter {
        it.name.startsWith("h2-") || it.name.startsWith("flyway-core-")
    }
    doFirst {
        systemProperty("easyshell.test.h2Templates", templates.get().directory.absolutePath)
        systemProperty("env.class.path", triggerClasspath.asPath)
        // The workflow executor reads the process environment on its own threads.
        // Always override any deployment key with a fresh test-only signing key.
        val signingKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        environment("EASYSHELL_DISPATCH_HMAC_KEY", Base64.getEncoder().encodeToString(signingKey))
    }
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showStandardStreams = true
    }
}
