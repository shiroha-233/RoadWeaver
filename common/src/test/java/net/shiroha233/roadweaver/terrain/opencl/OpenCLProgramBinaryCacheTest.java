package net.shiroha233.roadweaver.terrain.opencl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpenCLProgramBinaryCacheTest {
  @TempDir Path directory;

  @Test
  void sourceAndDriverChangesInvalidateCache() {
    Path original = OpenCLProgramBinaryCache.pathFor(directory, "source", "gpu-driver-1");
    assertNotEquals(
        original, OpenCLProgramBinaryCache.pathFor(directory, "source-2", "gpu-driver-1"));
    assertNotEquals(
        original, OpenCLProgramBinaryCache.pathFor(directory, "source", "gpu-driver-2"));
    assertNotEquals(
        original, OpenCLProgramBinaryCache.pathFor(directory, "source", "different-gpu"));
  }

  @Test
  void reloadsBinaryAndRejectsCorruption() throws Exception {
    Path path = OpenCLProgramBinaryCache.pathFor(directory, "source", "gpu-driver");
    byte[] binary = {1, 3, 5, 7};
    OpenCLProgramBinaryCache.write(path, binary);
    assertArrayEquals(binary, OpenCLProgramBinaryCache.read(path));

    byte[] entry = Files.readAllBytes(path);
    entry[entry.length - 1] ^= 1;
    Files.write(path, entry);
    assertNull(OpenCLProgramBinaryCache.read(path));
    Files.write(path, new byte[] {1});
    assertNull(OpenCLProgramBinaryCache.read(path));
  }

  @Test
  void boundsFileCountAndToleratesUnavailableDirectory() throws Exception {
    for (int i = 0; i < 40; i++) {
      OpenCLProgramBinaryCache.write(
          OpenCLProgramBinaryCache.pathFor(directory, "source" + i, "gpu"), new byte[] {1});
    }
    try (var files = Files.list(directory)) {
      assertEquals(32, files.count());
    }
    Path file = directory.resolve("unavailable");
    Files.writeString(file, "not a directory");
    Path path = OpenCLProgramBinaryCache.pathFor(file, "source", "gpu");
    OpenCLProgramBinaryCache.write(path, new byte[] {1});
    assertNull(OpenCLProgramBinaryCache.read(path));
  }
}
