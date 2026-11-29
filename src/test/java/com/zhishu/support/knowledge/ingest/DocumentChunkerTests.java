package com.zhishu.support.knowledge.ingest;

import com.zhishu.support.knowledge.KnowledgeFileType;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DocumentChunkerTests {

    @Test
    void prioritizesParagraphBoundariesAndOverlapsOnlyLongParagraphsByUnicodeCodePoints() {
        var chunks = chunker(5, 2).split(List.of(new TikaTextExtractor.TextPart("前言\n\n甲😀乙丙丁戊己\n\n结尾", null)),
                KnowledgeFileType.TXT);
        assertThat(chunks).containsExactly(
                new KnowledgeImportService.Chunk(0, "前言", List.of(), null),
                new KnowledgeImportService.Chunk(1, "甲😀乙丙丁", List.of(), null),
                new KnowledgeImportService.Chunk(2, "丙丁戊己", List.of(), null),
                new KnowledgeImportService.Chunk(3, "结尾", List.of(), null));
    }

    @Test
    void preservesSetextHeadingsAndDoesNotInterpretCodeFenceContentAsHeadings() {
        var chunks = chunker(100, 10).split(List.of(new TikaTextExtractor.TextPart("""
                Guide
                =====
                ## Spec ##
                ```text
                # Not a heading

                Body of the example
                ```
                ## Details
                More details
                """, null)), KnowledgeFileType.MARKDOWN);
        assertThat(chunks).containsExactly(
                new KnowledgeImportService.Chunk(0, "```text\n# Not a heading\n\nBody of the example\n```", List.of("Guide", "Spec"), null),
                new KnowledgeImportService.Chunk(1, "More details", List.of("Guide", "Details"), null));
    }

    @Test
    void persistsHeadingOnEachPieceOfALongParagraph() {
        var chunks = chunker(5, 1).split(List.of(new TikaTextExtractor.TextPart("# 标题\nabcdefgh", null)), KnowledgeFileType.MARKDOWN);
        assertThat(chunks).containsExactly(
                new KnowledgeImportService.Chunk(0, "abcde", List.of("标题"), null),
                new KnowledgeImportService.Chunk(1, "efgh", List.of("标题"), null));
    }

    @Test
    void canImportAnOtherwiseEmptyMarkdownDocumentWithATitle() {
        assertThat(chunker(10, 1).split(List.of(new TikaTextExtractor.TextPart("# 产品手册\n", null)), KnowledgeFileType.MARKDOWN))
                .containsExactly(new KnowledgeImportService.Chunk(0, "产品手册", List.of("产品手册"), null));
    }

    private static DocumentChunker chunker(int size, int overlap) {
        return new DocumentChunker(new KnowledgeImportProperties(Path.of("unused"), DataSize.ofKilobytes(1), 1000, 20, size, overlap));
    }
}
