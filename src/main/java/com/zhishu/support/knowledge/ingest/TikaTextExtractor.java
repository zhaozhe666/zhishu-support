package com.zhishu.support.knowledge.ingest;

import com.zhishu.support.knowledge.KnowledgeFileType;
import org.apache.tika.exception.TikaException;
import org.apache.tika.exception.WriteLimitReachedException;
import org.apache.tika.extractor.EmbeddedDocumentExtractor;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.pdf.PDFParser;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.apache.tika.parser.txt.TXTParser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Component
class TikaTextExtractor {

    private static final EmbeddedDocumentExtractor NO_EMBEDDED_DOCUMENTS = new EmbeddedDocumentExtractor() {
        @Override
        public boolean shouldParseEmbedded(Metadata metadata) {
            return false;
        }

        @Override
        public void parseEmbedded(InputStream input, ContentHandler handler, Metadata metadata, boolean outputHtml) {
            // 不解析附件、图片和 PDF 内嵌文档。
        }
    };
    private final int maxChars;

    TikaTextExtractor(KnowledgeImportProperties properties) {
        this.maxChars = properties.maxExtractedChars();
    }

    /** 调用方先校验格式及文本编码。页码为 PDF 中从 1 开始的物理页码，文本文件没有页码。 */
    List<TextPart> extract(Path file, KnowledgeFileType type) throws IOException {
        boolean pdf = type == KnowledgeFileType.PDF;
        var handler = new TextCollector(pdf, maxChars);
        var context = new ParseContext();
        context.set(EmbeddedDocumentExtractor.class, NO_EMBEDDED_DOCUMENTS);
        if (pdf) {
            var config = new PDFParserConfig();
            config.setOcrStrategy(PDFParserConfig.OCR_STRATEGY.NO_OCR);
            config.setExtractInlineImages(false);
            config.setExtractAcroFormContent(false);
            config.setExtractActions(false);
            config.setExtractAnnotationText(false);
            config.setCatchIntermediateIOExceptions(false);
            config.setMaxMainMemoryBytes(16L * 1024 * 1024);
            context.set(PDFParserConfig.class, config);
        }
        var parser = pdf ? new PDFParser() : new TXTParser((input, metadata) -> StandardCharsets.UTF_8);
        try (var input = TikaInputStream.get(file)) {
            try {
                parser.parse(input, handler, new Metadata(), context);
            } catch (IOException | SAXException | TikaException e) {
                if (WriteLimitReachedException.isWriteLimitReached(e)) {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "提取的文本超出长度限制");
                }
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "知识文档无法解析，可能已损坏或受密码保护");
            }
        }
        if (handler.parts.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    pdf ? "PDF 无可提取文本：若为扫描件，当前不支持 OCR" : "知识文档无可提取文本");
        }
        return List.copyOf(handler.parts);
    }

    record TextPart(String text, Integer pageNumber) {
    }

    private static final class TextCollector extends DefaultHandler {
        private final boolean pdf;
        private final int maxChars;
        private final List<TextPart> parts = new ArrayList<>();
        private int depth;
        private int captureDepth;
        private int pages;
        private int count;
        private StringBuilder text;

        private TextCollector(boolean pdf, int maxChars) {
            this.pdf = pdf;
            this.maxChars = maxChars;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes) {
            depth++;
            if (text == null && (pdf ? "div".equals(localName) && "page".equals(attributes.getValue("class"))
                    : "p".equals(localName))) {
                if (pdf) {
                    pages++;
                }
                captureDepth = depth;
                text = new StringBuilder();
            }
        }

        @Override
        public void characters(char[] chars, int start, int length) throws SAXException {
            if (text != null) {
                checkLimit(length);
                text.append(chars, start, length);
            }
        }

        @Override
        public void endElement(String uri, String localName, String qName) throws SAXException {
            if (text != null) {
                if (depth == captureDepth) {
                    String normalized = text.toString().replace("\r\n", "\n").replace('\r', '\n')
                            .replace('\f', '\n').replace("\u0000", "");
                    if (normalized.startsWith("\uFEFF")) {
                        normalized = normalized.substring(1);
                    }
                    if (normalized.codePoints().anyMatch(c -> !Character.isWhitespace(c)
                            && !Character.isSpaceChar(c) && !Character.isISOControl(c)
                            && Character.getType(c) != Character.FORMAT)) {
                        parts.add(new TextPart(normalized, pdf ? pages : null));
                    }
                    text = null;
                } else if (pdf && "p".equals(localName)) {
                    checkLimit(2);
                    text.append("\n\n");
                }
            }
            depth--;
        }

        private void checkLimit(int length) throws WriteLimitReachedException {
            if (length > maxChars - count) {
                throw new WriteLimitReachedException(maxChars);
            }
            count += length;
        }
    }
}
