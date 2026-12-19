package com.greytest.service.storage;

import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.greytest.exception.InvalidProjectSourceException;
import com.greytest.exception.StorageException;

import lombok.extern.slf4j.Slf4j;

/**
 * Quản lý lưu trữ source code trên đĩa: tạo thư mục riêng cho mỗi project,
 * giải nén ZIP, và xóa khi cần.
 */
@Slf4j
@Service
public class FileStorageService {

    private static final Set<String> ALWAYS_EXCLUDED_DIRS = Set.of(
            ".git", ".idea", ".gradle", "node_modules", "generated-sources", "generated-test-sources");
    private static final Set<String> BUILD_OUTPUT_DIRS = Set.of("target", "build", "out");
    private static final int MAX_ZIP_ENTRIES = 10_000;
    private static final long MAX_ZIP_ENTRY_BYTES = 50L * 1024 * 1024;
    private static final long MAX_ZIP_TOTAL_BYTES = 200L * 1024 * 1024;

    private final Path projectsRoot;

    public FileStorageService(@Value("${greytest.storage.path:./storage}") String storagePath) {
        this.projectsRoot = Path.of(storagePath, "projects").toAbsolutePath().normalize();
    }

    /** Tạo thư mục rỗng duy nhất cho một project (dùng cho clone GitHub). */
    public Path createProjectDir() {
        try {
            Path dir = projectsRoot.resolve(UUID.randomUUID().toString());
            Files.createDirectories(dir);
            return dir;
        } catch (IOException e) {
            throw new StorageException("Không tạo được thư mục lưu project", e);
        }
    }

    /** Giải nén file ZIP vào một thư mục project mới, trả về đường dẫn thư mục đó. */
    public Path storeZip(MultipartFile file) {
        Path dir = createProjectDir();
        try (ZipInputStream zis = new ZipInputStream(file.getInputStream())) {
            ZipEntry entry;
            int entryCount = 0;
            long totalBytes = 0;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    throw new InvalidProjectSourceException("File ZIP chứa quá nhiều entry");
                }
                totalBytes = extractEntry(zis, entry, dir, totalBytes);
            }
        } catch (ZipException | EOFException | IllegalArgumentException e) {
            delete(dir);
            throw new InvalidProjectSourceException(
                    "File ZIP không hợp lệ (file bị hỏng hoặc chứa tên file không phải UTF-8): " + e.getMessage());
        } catch (IOException e) {
            delete(dir);
            throw new StorageException("Không giải nén được file ZIP", e);
        } catch (RuntimeException e) {
            delete(dir);
            throw e;
        }
        return dir;
    }

    /** Lưu file jacoco.xml do user upload, trả về đường dẫn file đã lưu. */
    public Path storeCoverageXml(Long projectId, MultipartFile file) {
        try {
            Path dir = projectsRoot.resolveSibling("coverage").resolve(String.valueOf(projectId));
            Files.createDirectories(dir);
            Path target = dir.resolve(UUID.randomUUID() + ".xml");
            Files.copy(file.getInputStream(), target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        } catch (IOException e) {
            throw new StorageException("Không lưu được file coverage XML", e);
        }
    }

    /** Xóa toàn bộ thư mục source của project. */
    public void delete(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(this::deleteQuietly);
        } catch (IOException e) {
            log.warn("Không xóa được thư mục {}: {}", dir, e.getMessage());
        }
    }

    /** Chuẩn hóa đường dẫn entry ZIP từ Windows ('\') sang '/' để giải nén đúng thư mục trên Linux. */
    static String normalizeZipEntryName(String entryName) {
        if (entryName == null || entryName.isBlank()) {
            throw new InvalidProjectSourceException("File ZIP chứa đường dẫn không hợp lệ: " + entryName);
        }
        return entryName.replace('\\', '/');
    }

    private long extractEntry(ZipInputStream zis, ZipEntry entry, Path dir, long totalBytes) throws IOException {
        String normalizedName = normalizeZipEntryName(entry.getName());
        boolean directory = entry.isDirectory() || normalizedName.endsWith("/");
        // Chống zip-slip: entry không được trỏ ra ngoài thư mục đích
        Path target = dir.resolve(normalizedName).normalize();
        if (!target.startsWith(dir) || (!directory && target.equals(dir))) {
            throw new InvalidProjectSourceException("File ZIP chứa đường dẫn không hợp lệ: " + entry.getName());
        }
        boolean excluded = isExcludedPath(dir.relativize(target));
        if (directory) {
            if (!excluded) {
                Files.createDirectories(target);
            }
        } else if (!excluded) {
            Files.createDirectories(target.getParent());
        }
        long entryBytes = 0;
        byte[] buffer = new byte[8192];
        try (OutputStream output = excluded || directory
                ? OutputStream.nullOutputStream()
                : Files.newOutputStream(target)) {
            int read;
            while ((read = zis.read(buffer)) != -1) {
                entryBytes += read;
                totalBytes += read;
                if (entryBytes > MAX_ZIP_ENTRY_BYTES || totalBytes > MAX_ZIP_TOTAL_BYTES) {
                    throw new InvalidProjectSourceException("File ZIP vượt quá giới hạn kích thước cho phép");
                }
                output.write(buffer, 0, read);
            }
        }
        return totalBytes;
    }

    private static boolean isExcludedPath(Path relativePath) {
        boolean underSrc = false;
        for (Path segment : relativePath) {
            String name = segment.toString();
            if (ALWAYS_EXCLUDED_DIRS.contains(name)) {
                return true;
            }
            if (!underSrc && BUILD_OUTPUT_DIRS.contains(name)) {
                return true;
            }
            if ("src".equals(name)) {
                underSrc = true;
            }
        }
        return false;
    }

    private void deleteQuietly(Path path) {
        try {
            Files.delete(path);
        } catch (IOException e) {
            log.warn("Không xóa được {}: {}", path, e.getMessage());
        }
    }
}
