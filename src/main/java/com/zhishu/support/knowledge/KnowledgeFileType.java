package com.zhishu.support.knowledge;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public enum KnowledgeFileType {
    PDF("pdf"), TXT("txt"), MARKDOWN("md");

    private final String storageExtension;

    KnowledgeFileType(String storageExtension) {
        this.storageExtension = storageExtension;
    }

    public String storageExtension() {
        return storageExtension;
    }

    public static KnowledgeFileType fromExtension(String extension) {
        return switch (extension) {
            case "pdf" -> PDF;
            case "txt" -> TXT;
            case "md", "markdown" -> MARKDOWN;
            default -> throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "仅支持 PDF、TXT 和 Markdown 文件");
        };
    }
}
