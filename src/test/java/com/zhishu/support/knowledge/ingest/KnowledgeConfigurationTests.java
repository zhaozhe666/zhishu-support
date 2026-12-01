package com.zhishu.support.knowledge.ingest;

import com.zhishu.support.knowledge.KnowledgeFileType;
import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeConfigurationTests {

    private ApplicationContextRunner configWithEnvironment(Map<String, Object> env) {
        return new ApplicationContextRunner()
                .withPropertyValues("spring.config.location=classpath:/application.yaml", "spring.profiles.active=test")
                .withInitializer(context -> {
                    var sources = context.getEnvironment().getPropertySources();
                    // 不使用真实进程环境或 JVM 参数；这里只加载项目 YAML 和明确提供的测试值。
                    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                    sources.replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env));
                    new ConfigDataApplicationContextInitializer().initialize(context);
                })
                .withUserConfiguration(BindingConfig.class)
                .withBean(DocumentChunker.class);
    }

    @Test
    void bindsKnowledgeDefaultsFromApplicationYaml() {
        configWithEnvironment(Map.of()).run(context -> {
            assertThat(context).hasNotFailed();
            var embedding = context.getBean(KnowledgeEmbeddingProperties.class);
            var imports = context.getBean(KnowledgeImportProperties.class);
            assertThat(embedding.endpoint()).isEqualTo(URI.create("https://api.siliconflow.cn/v1/embeddings"));
            assertThat(embedding.model()).isEqualTo("Qwen/Qwen3-Embedding-8B");
            assertThat(embedding.dimensions()).isEqualTo(2048);
            assertThat(embedding.apiKey()).isEmpty();
            assertThat(embedding.documentTimeout()).isEqualTo(Duration.ofSeconds(60));
            assertThat(imports.chunkSize()).isEqualTo(700);
            assertThat(imports.overlap()).isEqualTo(70);
            assertThat(imports.maxChunks()).isEqualTo(500);
        });
    }

    @Test
    void defaultChunkingKeepsShortParagraphsAndSplitsLongParagraphByUnicodeCodePoints() {
        configWithEnvironment(Map.of()).run(context -> {
            String overlap = "😀".repeat(70);
            String first = "甲".repeat(630) + overlap;
            String remainder = "乙".repeat(50);
            var chunks = context.getBean(DocumentChunker.class).split(List.of(new TikaTextExtractor.TextPart(
                    "# 前言\n说明一。\n\n说明二。\n# 正文\n" + first + remainder + "\n# 结尾\n结束。", null)),
                    KnowledgeFileType.MARKDOWN);
            assertThat(chunks).containsExactly(
                    new KnowledgeImportService.Chunk(0, "说明一。\n\n说明二。", List.of("前言"), null),
                    new KnowledgeImportService.Chunk(1, first, List.of("正文"), null),
                    new KnowledgeImportService.Chunk(2, overlap + remainder, List.of("正文"), null),
                    new KnowledgeImportService.Chunk(3, "结束。", List.of("结尾"), null));
        });
    }

    @Test
    void endpointEnvironmentOverrideAndChunkPropertiesAffectBehavior() {
        configWithEnvironment(Map.of("KNOWLEDGE_EMBEDDING_ENDPOINT", "https://example.invalid/alternate/embeddings"))
                .withPropertyValues("app.knowledge.import.chunk-size=4", "app.knowledge.import.overlap=1",
                        "app.knowledge.import.max-chunks=2")
                .run(context -> {
                    var embedding = context.getBean(KnowledgeEmbeddingProperties.class);
                    assertThat(embedding.endpoint()).isEqualTo(URI.create("https://example.invalid/alternate/embeddings"));
                    var chunker = context.getBean(DocumentChunker.class);
                    assertThat(chunker.split(List.of(new TikaTextExtractor.TextPart("A😀BCD", null)), KnowledgeFileType.TXT))
                            .extracting(KnowledgeImportService.Chunk::content).containsExactly("A😀BC", "CD");
                    assertThatThrownBy(() -> chunker.split(List.of(new TikaTextExtractor.TextPart("abcdefgh", null)),
                            KnowledgeFileType.TXT)).isInstanceOfSatisfying(ResponseStatusException.class,
                            e -> assertThat(e.getReason()).contains("分片数超出限制"));
                });
    }

    @Test
    void documentTimeoutCanBeOverriddenAndRejectsZero() {
        configWithEnvironment(Map.of("KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT", "12s")).run(context ->
                assertThat(context.getBean(KnowledgeEmbeddingProperties.class).documentTimeout()).isEqualTo(Duration.ofSeconds(12)));
        configWithEnvironment(Map.of("KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT", "0s")).run(context ->
                assertThat(context).hasFailed().getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining("单篇文档 Embedding 总时限"));
    }

    @Test
    void rejectsDimensionsThatDoNotMatchTheDatabaseColumn() {
        configWithEnvironment(Map.of()).withPropertyValues("app.knowledge.embedding.dimensions=1024").run(context ->
                assertThat(context).hasFailed().getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining("vector(2048)"));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 4})
    void rejectsOverlapOutsideAllowedRange(int overlap) {
        configWithEnvironment(Map.of()).withPropertyValues("app.knowledge.import.chunk-size=4", "app.knowledge.import.overlap=" + overlap)
                .run(context -> assertThat(context).hasFailed().getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining("知识文档导入限制配置无效"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties({KnowledgeEmbeddingProperties.class, KnowledgeImportProperties.class})
    static class BindingConfig {
    }
}
