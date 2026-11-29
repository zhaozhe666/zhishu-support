package com.zhishu.support.knowledge.ingest;

import com.zhishu.support.knowledge.KnowledgeFileType;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaType;
import org.apache.tika.mime.MimeTypes;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

@Component
class UploadValidator {

    private static final Pattern RESERVED_NAME = Pattern.compile(
            "CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[1-9¹²³]", Pattern.CASE_INSENSITIVE);
    private static final String FORBIDDEN_CHARS = "<>:\"/\\|?*";
    private final long maxBytes;
    private final MimeTypes mimeTypes = MimeTypes.getDefaultMimeTypes();

    UploadValidator(KnowledgeImportProperties properties) {
        this.maxBytes = properties.maxFileSize().toBytes();
    }

    UploadSpec validateMetadata(String name, long declaredSize) {
        if (name == null || name.isBlank() || !name.equals(name.strip()) || name.startsWith(".")
                || name.endsWith(".") || name.length() > 255 || name.getBytes(StandardCharsets.UTF_8).length > 255
                || name.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                        || Character.getType(c) == Character.SURROGATE || FORBIDDEN_CHARS.indexOf(c) >= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识文档文件名不合法");
        }
        int firstDot = name.indexOf('.');
        if (firstDot < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识文档文件名必须包含扩展名");
        }
        if (RESERVED_NAME.matcher(name.substring(0, firstDot).stripTrailing()).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识文档文件名不合法");
        }
        if (declaredSize <= 0) {
            throw emptyUpload();
        }
        if (declaredSize > maxBytes) {
            throw fileTooLarge();
        }
        return new UploadSpec(name, KnowledgeFileType.fromExtension(name.substring(name.lastIndexOf('.') + 1)
                .toLowerCase(Locale.ROOT)));
    }

    /** 不传文件名或 HTTP Content-Type 给探测器；TXT 和 Markdown 可以共享同一内容类型。 */
    void validateContent(Path file, KnowledgeFileType type) throws IOException {
        MediaType detected;
        try (var input = new BufferedInputStream(Files.newInputStream(file))) {
            detected = mimeTypes.detect(input, new Metadata());
        }
        if (type == KnowledgeFileType.PDF) {
            if (!MediaType.application("pdf").equals(detected)) {
                throw formatMismatch();
            }
        } else {
            if (!MediaType.TEXT_PLAIN.equals(detected) && !MediaType.text("markdown").equals(detected)
                    && !MediaType.OCTET_STREAM.equals(detected)) {
                throw formatMismatch();
            }
            validateUtf8Text(file);
        }
    }

    private static void validateUtf8Text(Path file) throws IOException {
        // CharsetDecoder 默认 REPORT，禁止以替换字符把无效字节当作文本接收。
        try (var reader = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8.newDecoder())) {
            char[] buffer = new char[4096];
            for (int read; (read = reader.read(buffer)) != -1; ) {
                for (int i = 0; i < read; i++) {
                    char c = buffer[i];
                    if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') {
                        throw formatMismatch();
                    }
                }
            }
        } catch (CharacterCodingException e) {
            throw formatMismatch();
        }
    }

    static ResponseStatusException emptyUpload() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识文档文件不能为空");
    }

    static ResponseStatusException fileTooLarge() {
        return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "知识文档文件大小超出限制");
    }

    private static ResponseStatusException formatMismatch() {
        return new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "文件内容与支持的格式不符（TXT 和 Markdown 必须为 UTF-8 纯文本）");
    }

    record UploadSpec(String originalName, KnowledgeFileType type) {
    }
}
