package com.zhishu.support.knowledge.ingest;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import java.nio.file.Path;

@ConfigurationProperties("app.knowledge.import")
public record KnowledgeImportProperties(
        @DefaultValue("uploads/knowledge") Path storageRoot,
        @DefaultValue("10MB") DataSize maxFileSize,
        @DefaultValue("200000") int maxExtractedChars,
        int maxChunks,
        int chunkSize,
        int overlap
) {
    public KnowledgeImportProperties {
        if (maxFileSize.toBytes() <= 0 || maxExtractedChars <= 0 || maxChunks <= 0
                || chunkSize <= 0 || overlap < 0 || overlap >= chunkSize) {
            throw new IllegalArgumentException("知识文档导入限制配置无效");
        }
    }
}
