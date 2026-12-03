package com.zhishu.support.knowledge.ingest;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.knowledge.KnowledgeFileType;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.unit.DataSize;
import org.springframework.web.server.ResponseStatusException;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeImportServiceTests {

    private static final LoginUser ADMIN = new LoginUser(7L, "admin", List.of("CUSTOMER", "ADMIN"));
    @TempDir
    Path tempDir;

    @Test
    void importsUtf8TxtWithoutTrustingClientContentTypeAndPreservesOriginalBytes() throws IOException {
        String source = "\uFEFF账户使用说明\r\n第二行\r\n\r\n另一个段落。";
        var upload = new MockMultipartFile("file", "账户说明.TXT", "application/pdf", source.getBytes(StandardCharsets.UTF_8));
        var document = service(defaults()).prepare(ADMIN, upload);

        assertThat(document.originalName()).isEqualTo("账户说明.TXT");
        assertThat(document.type()).isEqualTo(KnowledgeFileType.TXT);
        assertThat(document.sizeBytes()).isEqualTo(upload.getSize());
        assertThat(document.storageKey()).matches("[a-f0-9-]{36}\\.txt");
        assertThat(Files.readAllBytes(root().resolve(document.storageKey()))).isEqualTo(upload.getBytes());
        assertThat(document.chunks()).containsExactly(new KnowledgeImportService.Chunk(0,
                "账户使用说明\n第二行\n\n另一个段落。", List.of(), null));
        new KnowledgeFileStorage(defaults()).delete(document.storageKey());
        assertNoStoredFiles();
    }

    @Test
    void markdownMayHaveTheSameContentAsTxtAndUsesHeadingsWhenAvailable() {
        var plainMarkdown = service(defaults()).prepare(ADMIN, text("README.md", "普通说明文字。"));
        assertThat(plainMarkdown.type()).isEqualTo(KnowledgeFileType.MARKDOWN);
        assertThat(plainMarkdown.chunks()).containsExactly(new KnowledgeImportService.Chunk(0, "普通说明文字。", List.of(), null));
        var document = service(defaults()).prepare(ADMIN, text("使用指南.MARKDOWN", """
                # 使用指南
                ## 登录与密码
                从登录页进入。

                使用邮箱验证码。

                ## 报表导出
                点击导出按钮。
                """));
        assertThat(document.chunks()).containsExactly(
                new KnowledgeImportService.Chunk(0, "从登录页进入。\n\n使用邮箱验证码。", List.of("使用指南", "登录与密码"), null),
                new KnowledgeImportService.Chunk(1, "点击导出按钮。", List.of("使用指南", "报表导出"), null));
    }

    @Test
    void readsTextFromPdfAndKeepsPhysicalPageNumbersAcrossAnImageOnlyPage() throws IOException {
        byte[] pdf = pdf(true);
        var doc = service(defaults()).prepare(ADMIN, new MockMultipartFile("file", "guide.pdf", "text/plain", pdf));

        assertThat(doc.type()).isEqualTo(KnowledgeFileType.PDF);
        assertThat(doc.storageKey()).endsWith(".pdf");
        assertThat(doc.chunks()).containsExactly(
                new KnowledgeImportService.Chunk(0, "Reset the password.", List.of(), 1),
                new KnowledgeImportService.Chunk(1, "Export the report.", List.of(), 3));
    }

    @Test
    void refusesImageOnlyPdfWithExplicitNoOcrErrorAndRemovesFile() throws IOException {
        var file = new MockMultipartFile("file", "scan.pdf", "application/pdf", pdf(false));
        assertProblem(() -> service(defaults()).prepare(ADMIN, file), 422, "当前不支持 OCR");
        assertNoStoredFiles();
    }

    @Test
    void distinguishesEmptyUploadFromWhitespaceOnlyText() throws IOException {
        assertProblem(() -> service(defaults()).prepare(ADMIN, text("empty.txt", "")), 400, "不能为空");
        assertProblem(() -> service(defaults()).prepare(ADMIN, text("blank.md", "\uFEFF \t\r\n\u00A0")), 422, "无可提取文本");
        assertNoStoredFiles();
    }

    @ParameterizedTest
    @ValueSource(strings = {"../secret.txt", "folder\\guide.md", "C:guide.pdf", "guide.txt ", "NUL.md", "bad\nname.txt", ".hidden.md"})
    void rejectsUnsafeNamesBeforeAccessingStorage(String name) {
        assertProblem(() -> service(defaults()).prepare(ADMIN, text(name, "安全示例")), 400, "文件名不合法");
        assertThat(root()).doesNotExist();
    }

    @Test
    void checksRealFormatsAndRejectsMalformedUtf8InsteadOfSilentlyReplacingBytes() throws IOException {
        var importer = service(defaults());
        assertProblem(() -> importer.prepare(ADMIN, text("file.docx", "Example")), 415, "仅支持");
        assertProblem(() -> importer.prepare(ADMIN, text("fake.pdf", "不是 PDF 数据")), 415, "文件内容");
        assertProblem(() -> importer.prepare(ADMIN, new MockMultipartFile("file", "wrong.txt", "text/plain", pdf(true))), 415, "文件内容");
        assertProblem(() -> importer.prepare(ADMIN, new MockMultipartFile("file", "invalid.md", "text/markdown",
                new byte[]{'x', ' ', (byte) 0xc3, (byte) 0x28})), 415, "文件内容");
        assertProblem(() -> importer.prepare(ADMIN, text("control.txt", "abc\u0000def")), 415, "文件内容");
        assertNoStoredFiles();
    }

    @Test
    void rejectsInvalidPdfEvenWhenTheSignatureLooksRight() throws IOException {
        var file = text("broken.pdf", "%PDF-1.7\nInvalid pdf\n%%EOF");
        assertProblem(() -> service(defaults()).prepare(ADMIN, file), 422, "无法解析");
        assertNoStoredFiles();
    }

    @Test
    void enforcesDeclaredAndActualFileSizesWithoutLeavingPartialFile() throws IOException {
        var importer = service(new KnowledgeImportProperties(root(), DataSize.ofBytes(4), 100, 20, 8, 1));
        assertProblem(() -> importer.prepare(ADMIN, text("long.txt", "12345")), 413, "大小超出限制");
        var underestimated = new MockMultipartFile("file", "short.txt", "text/plain", new byte[9]) {
            @Override
            public long getSize() {
                return 3;
            }
        };
        assertProblem(() -> importer.prepare(ADMIN, underestimated), 413, "大小超出限制");
        assertNoStoredFiles();
        assertThat(importer.prepare(ADMIN, text("at-limit.txt", "1234")).sizeBytes()).isEqualTo(4);
    }

    @Test
    void enforcesExtractionLimitsForTextAndPdfAndCleansRejectedFiles() throws IOException {
        var importer = service(new KnowledgeImportProperties(root(), DataSize.ofMegabytes(1), 8, 10, 8, 1));
        assertProblem(() -> importer.prepare(ADMIN, text("long.txt", "123456789")), 422, "文本超出长度限制");
        assertProblem(() -> importer.prepare(ADMIN, new MockMultipartFile("file", "long.pdf", null, pdf(true))),
                422, "文本超出长度限制");
        assertNoStoredFiles();
    }

    @Test
    void abortsWhenTheChunkCountIsExceededInsteadOfReturningPartialResults() throws IOException {
        var importer = service(new KnowledgeImportProperties(root(), DataSize.ofKilobytes(1), 100, 1, 5, 1));
        assertProblem(() -> importer.prepare(ADMIN, text("many.txt", "123456789")), 422, "分片数超出限制");
        assertNoStoredFiles();
    }

    @Test
    void requiresAdminBeforeReadingTheUpload() {
        var importer = service(defaults());
        assertProblem(() -> importer.prepare(null, null), 401, "未认证");
        assertProblem(() -> importer.prepare(new LoginUser(9L, "agent", List.of("AGENT")), null), 403, "仅管理员");
        assertThat(root()).doesNotExist();
    }

    @Test
    void reportsSanitizedSystemErrorWhenStorageCannotBeCreated() throws IOException {
        Files.writeString(root(), "not a directory");
        assertProblem(() -> service(defaults()).prepare(ADMIN, text("guide.txt", "示例文档")), 500, "知识文档导入失败，请联系管理员");
    }

    private KnowledgeImportProperties defaults() {
        return new KnowledgeImportProperties(root(), DataSize.ofMegabytes(10), 200000, 500, 700, 70);
    }

    private static KnowledgeImportService service(KnowledgeImportProperties properties) {
        return new KnowledgeImportService(new UploadValidator(properties), new KnowledgeFileStorage(properties),
                new TikaTextExtractor(properties), new DocumentChunker(properties));
    }

    private Path root() {
        return tempDir.resolve("knowledge");
    }

    private void assertNoStoredFiles() throws IOException {
        try (var files = Files.list(root())) {
            assertThat(files).isEmpty();
        }
    }

    private static MockMultipartFile text(String name, String content) {
        return new MockMultipartFile("file", name, "text/plain", content.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertProblem(ThrowingCallable run, int status, String detailPart) {
        assertThatThrownBy(run).isInstanceOfSatisfying(ResponseStatusException.class, exception -> {
            assertThat(exception.getStatusCode().value()).isEqualTo(status);
            assertThat(exception.getReason()).contains(detailPart);
        });
    }

    private static byte[] pdf(boolean withText) throws IOException {
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            if (withText) {
                addPageWithText(document, "Reset the password.");
            }
            var scan = new PDPage();
            document.addPage(scan);
            try (var stream = new PDPageContentStream(document, scan)) {
                var raster = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
                stream.drawImage(LosslessFactory.createFromImage(document, raster), 40, 100, 100, 100);
            }
            if (withText) {
                addPageWithText(document, "Export the report.");
            }
            document.save(out);
            return out.toByteArray();
        }
    }

    private static void addPageWithText(PDDocument document, String content) throws IOException {
        var page = new PDPage();
        document.addPage(page);
        try (var stream = new PDPageContentStream(document, page)) {
            stream.beginText();
            stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
            stream.newLineAtOffset(72, 720);
            stream.showText(content);
            stream.endText();
        }
    }
}
