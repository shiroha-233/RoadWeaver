package net.shiroha233.roadweaver.terrain.opencl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class OpenCLProgramBinaryCache {
  private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
  private static final int DIGEST_BYTES = 32;
  private static final int MAX_BINARY_BYTES = 64 * 1024 * 1024;
  private static final long MAX_CACHE_BYTES = 128L * 1024 * 1024;
  private static final int MAX_FILES = 32;

  private OpenCLProgramBinaryCache() {}

  static Path pathFor(String source, String deviceFingerprint) {
    Path directory =
        Path.of(System.getProperty("roadweaver.opencl.cacheDirectory", "cache/roadweaver/opencl"));
    return pathFor(directory, source, deviceFingerprint);
  }

  static Path pathFor(Path directory, String source, String deviceFingerprint) {
    String identity = "roadweaver-opencl-v1\0" + deviceFingerprint + "\0" + source;
    String key = HexFormat.of().formatHex(digest(identity.getBytes(StandardCharsets.UTF_8)));
    return directory.resolve(key + ".bin");
  }

  static byte[] read(Path path) {
    try {
      long size = Files.size(path);
      if (size <= DIGEST_BYTES || size > MAX_BINARY_BYTES + DIGEST_BYTES) {
        return null;
      }
      byte[] entry = Files.readAllBytes(path);
      byte[] binary = Arrays.copyOfRange(entry, DIGEST_BYTES, entry.length);
      if (!MessageDigest.isEqual(Arrays.copyOf(entry, DIGEST_BYTES), digest(binary))) {
        return null;
      }
      try {
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis()));
      } catch (IOException ignored) {
      }
      return binary;
    } catch (IOException | SecurityException failure) {
      return null;
    }
  }

  static void write(Path path, byte[] binary) {
    if (binary.length == 0 || binary.length > MAX_BINARY_BYTES) {
      return;
    }
    Path temporary = null;
    try {
      Files.createDirectories(path.getParent());
      byte[] entry = new byte[DIGEST_BYTES + binary.length];
      System.arraycopy(digest(binary), 0, entry, 0, DIGEST_BYTES);
      System.arraycopy(binary, 0, entry, DIGEST_BYTES, binary.length);
      temporary = Files.createTempFile(path.getParent(), "program-", ".tmp");
      Files.write(temporary, entry);
      try {
        Files.move(
            temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException ignored) {
        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
      }
      trim(path.getParent());
    } catch (IOException | SecurityException failure) {
      LOGGER.debug("OpenCL 二进制缓存写入失败: {}", failure.getMessage());
    } finally {
      if (temporary != null) {
        try {
          Files.deleteIfExists(temporary);
        } catch (IOException | SecurityException ignored) {
        }
      }
    }
  }

  private static synchronized void trim(Path directory) throws IOException {
    List<Path> entries;
    try (var files = Files.list(directory)) {
      entries =
          files
              .filter(path -> path.getFileName().toString().matches("[0-9a-f]{64}\\.bin"))
              .sorted(Comparator.comparing(OpenCLProgramBinaryCache::lastModified).reversed())
              .toList();
    }
    long bytes = 0;
    for (int i = 0; i < entries.size(); i++) {
      Path entry = entries.get(i);
      bytes += Files.size(entry);
      if (i >= MAX_FILES || bytes > MAX_CACHE_BYTES) {
        Files.deleteIfExists(entry);
      }
    }
  }

  private static FileTime lastModified(Path path) {
    try {
      return Files.getLastModifiedTime(path);
    } catch (IOException failure) {
      return FileTime.fromMillis(0);
    }
  }

  private static byte[] digest(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }
}
