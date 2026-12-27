package io.legacypilot.server.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Browses directories visible to the authenticated local backend, never uploads file contents. */
@RestController
public class DirectoryController {
  @GetMapping("/api/v1/projects/directories")
  DirectoryListing list(@RequestParam(required = false) String path) {
    try {
      var requested =
          Path.of(path == null || path.isBlank() ? System.getProperty("user.dir") : path);
      if (!requested.isAbsolute()) {
        throw new IllegalArgumentException("目录必须是绝对路径");
      }
      var root = requested.toRealPath();
      if (!Files.isDirectory(root)) {
        throw new IllegalArgumentException("请选择目录");
      }
      try (var children = Files.list(root)) {
        var entries =
            children
                .filter(p -> !Files.isSymbolicLink(p) && Files.isDirectory(p))
                .filter(
                    p ->
                        !java.util.Objects.requireNonNull(p.getFileName())
                            .toString()
                            .startsWith("."))
                .sorted(
                    Comparator.comparing(
                        p -> java.util.Objects.requireNonNull(p.getFileName()).toString(),
                        String.CASE_INSENSITIVE_ORDER))
                .limit(500)
                .map(
                    p ->
                        new DirectoryEntry(
                            java.util.Objects.requireNonNull(p.getFileName()).toString(),
                            p.toString()))
                .toList();
        var parent = root.getParent();
        return new DirectoryListing(
            root.toString(), parent == null ? null : parent.toString(), entries);
      }
    } catch (IOException exception) {
      throw new IllegalArgumentException("无法浏览此目录，请检查后端路径和访问权限", exception);
    }
  }

  public record DirectoryEntry(String name, String path) {}

  public record DirectoryListing(String path, String parent, List<DirectoryEntry> directories) {
    public DirectoryListing {
      directories = List.copyOf(directories);
    }
  }
}
