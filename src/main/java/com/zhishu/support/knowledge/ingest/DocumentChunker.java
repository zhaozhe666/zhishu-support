package com.zhishu.support.knowledge.ingest;

import com.zhishu.support.knowledge.KnowledgeFileType;
import com.zhishu.support.knowledge.ingest.KnowledgeImportService.Chunk;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
class DocumentChunker {

    private static final Pattern ATX_HEADING = Pattern.compile(" {0,3}(#{1,6})(?:[ \\t]+|$)(.*)");
    private static final Pattern SETEXT_UNDERLINE = Pattern.compile(" {0,3}(=+|-+)[ \\t]*");
    private static final Pattern FENCE = Pattern.compile(" {0,3}(`{3,}|~{3,})(.*)");
    private final int chunkSize;
    private final int overlap;
    private final int maxChunks;

    DocumentChunker(KnowledgeImportProperties properties) {
        this.chunkSize = properties.chunkSize();
        this.overlap = properties.overlap();
        this.maxChunks = properties.maxChunks();
    }

    List<Chunk> split(List<TikaTextExtractor.TextPart> parts, KnowledgeFileType type) {
        var result = new Accumulator();
        for (var part : parts) {
            result.pageNumber = part.pageNumber();
            if (type == KnowledgeFileType.MARKDOWN) {
                splitMarkdown(part.text(), result);
            } else {
                part.text().lines().forEach(result::plainLine);
            }
            result.endSection(); // 不跨页合并，避免为混合来源的片段标注单一页码。
        }
        if (result.chunks.isEmpty() && !result.path().isEmpty()) {
            // 只有标题的 Markdown 仍有文本，不将其错误地当成空文件。
            result.addParagraph(result.path().getLast());
            result.flushChunk();
        }
        if (result.chunks.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "知识文档无可分片的文本");
        }
        return List.copyOf(result.chunks);
    }

    private static void splitMarkdown(String text, Accumulator result) {
        String fence = null;
        for (String line : text.lines().toList()) {
            var marker = FENCE.matcher(line);
            boolean hasFence = marker.matches();
            if (fence != null) {
                result.appendLine(line);
                if (hasFence && marker.group(1).charAt(0) == fence.charAt(0)
                        && marker.group(1).length() >= fence.length() && marker.group(2).isBlank()) {
                    result.flushParagraph();
                    fence = null;
                }
                continue;
            }
            if (hasFence && (marker.group(1).charAt(0) == '~' || marker.group(2).indexOf('`') < 0)) {
                result.flushParagraph();
                result.appendLine(line);
                fence = marker.group(1);
                continue;
            }
            var atx = ATX_HEADING.matcher(line);
            if (atx.matches()) {
                String title = atx.group(2).replaceFirst("[ \\t]+#+[ \\t]*$", "").strip();
                if (!title.isEmpty()) {
                    result.heading(atx.group(1).length(), title);
                    continue;
                }
            }
            var underline = SETEXT_UNDERLINE.matcher(line);
            if (underline.matches() && result.paragraphLines == 1
                    && !result.paragraph.toString().startsWith("    ") && result.paragraph.charAt(0) != '\t') {
                String title = result.paragraph.toString().strip();
                result.clearParagraph();
                result.heading(underline.group(1).charAt(0) == '=' ? 1 : 2, title);
                continue;
            }
            result.plainLine(line);
        }
    }

    private record Heading(int level, String text) {
    }

    private final class Accumulator {
        private final List<Chunk> chunks = new ArrayList<>();
        private final List<Heading> headings = new ArrayList<>();
        private final StringBuilder paragraph = new StringBuilder();
        private final StringBuilder chunk = new StringBuilder();
        private Integer pageNumber;
        private int paragraphLines;
        private int chunkLength;

        private List<String> path() {
            return headings.stream().map(Heading::text).toList();
        }

        private void heading(int level, String title) {
            endSection();
            while (!headings.isEmpty() && headings.getLast().level() >= level) {
                headings.removeLast();
            }
            headings.add(new Heading(level, title));
        }

        private void plainLine(String line) {
            if (line.isBlank()) {
                flushParagraph();
            } else {
                appendLine(line);
            }
        }

        private void appendLine(String line) {
            if (paragraphLines++ > 0) {
                paragraph.append('\n');
            }
            paragraph.append(line);
        }

        private void clearParagraph() {
            paragraph.setLength(0);
            paragraphLines = 0;
        }

        private void flushParagraph() {
            String content = paragraph.toString().strip();
            clearParagraph();
            if (!content.isEmpty()) {
                addParagraph(content);
            }
        }

        private void addParagraph(String content) {
            int length = content.codePointCount(0, content.length());
            if (length > chunkSize) {
                flushChunk();
                for (int start = 0, remaining = length; ; ) {
                    int window = Math.min(chunkSize, remaining);
                    int end = content.offsetByCodePoints(start, window);
                    emit(content.substring(start, end));
                    if (window == remaining) {
                        break;
                    }
                    int step = chunkSize - overlap;
                    start = content.offsetByCodePoints(start, step);
                    remaining -= step;
                }
                return;
            }
            if (!chunk.isEmpty() && (long) chunkLength + 2 + length > chunkSize) {
                flushChunk();
            }
            if (!chunk.isEmpty()) {
                chunk.append("\n\n");
                chunkLength += 2;
            }
            chunk.append(content);
            chunkLength += length;
        }

        private void endSection() {
            flushParagraph();
            flushChunk();
        }

        private void flushChunk() {
            if (!chunk.isEmpty()) {
                emit(chunk.toString());
                chunk.setLength(0);
                chunkLength = 0;
            }
        }

        private void emit(String content) {
            if (content.isBlank()) {
                return;
            }
            if (chunks.size() >= maxChunks) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "知识文档分片数超出限制");
            }
            chunks.add(new Chunk(chunks.size(), content, path(), pageNumber));
        }
    }
}
