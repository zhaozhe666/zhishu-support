package com.zhishu.support.knowledge.ingest;

import com.zhishu.support.knowledge.KnowledgeFileType;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
class KnowledgeFileStorage {

    private static final Pattern STORAGE_KEY = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(?:pdf|txt|md)");
    private final Path root;
    private final long maxBytes;

    KnowledgeFileStorage(KnowledgeImportProperties properties) {
        this.root = properties.storageRoot().toAbsolutePath().normalize();
        this.maxBytes = properties.maxFileSize().toBytes();
    }

    /** 流由调用方关闭。文件只由服务端生成的 key 定位，永不使用用户文件名。 */
    StoredFile save(InputStream source, KnowledgeFileType type) throws IOException {
        Files.createDirectories(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Knowledge storage root must be a directory, not a symbolic link");
        }
        String key = UUID.randomUUID() + "." + type.storageExtension();
        Path path = resolve(key);
        var digest = sha256();
        long size = 0;
        boolean created = false;
        try (var destination = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            created = true;
            byte[] buffer = new byte[8192];
            for (int read; (read = source.read(buffer)) != -1; ) {
                if (read > maxBytes - size) {
                    throw UploadValidator.fileTooLarge();
                }
                destination.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                size += read;
            }
            if (size == 0) {
                throw UploadValidator.emptyUpload();
            }
        } catch (IOException | RuntimeException failure) {
            if (created) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException cleanupFailure) {
                    // 不能假装已清理，保留原失败及磁盘清理异常供服务端定位。
                    cleanupFailure.addSuppressed(failure);
                    throw cleanupFailure;
                }
            }
            throw failure;
        }
        return new StoredFile(key, size, HexFormat.of().formatHex(digest.digest()));
    }

    Path file(String key) throws IOException {
        Path path = resolve(key);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Knowledge file is not a regular file");
        }
        return path;
    }

    void delete(String key) throws IOException {
        Path path = resolve(key);
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Knowledge storage root is not a regular directory");
        }
        Files.deleteIfExists(path);
    }

    private Path resolve(String key) {
        if (key == null || !STORAGE_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid knowledge storage key");
        }
        return root.resolve(key);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    record StoredFile(String key, long sizeBytes, String contentSha256) {
    }
}
