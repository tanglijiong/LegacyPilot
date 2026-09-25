package io.legacypilot.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.errors.LargeObjectException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;

/** Pure-Java Git operations shared by the portable runtime. */
public final class GitRepositoryAccess {

  private GitRepositoryAccess() {}

  public static Optional<Path> findWorkTree(Path candidate) {
    try (var repository = open(candidate)) {
      return repository.isBare()
          ? Optional.empty()
          : Optional.of(repository.getWorkTree().toPath().toRealPath());
    } catch (RuntimeException | IOException exception) {
      return Optional.empty();
    }
  }

  public static String resolveCommit(Path repositoryPath, String revision) {
    try (var repository = open(repositoryPath)) {
      var reference = revision == null || revision.isBlank() ? Constants.HEAD : revision;
      if (reference.startsWith("-")) {
        throw new WorkspaceException("Git revision must not start with '-'");
      }
      var commit = repository.resolve(reference + "^{commit}");
      if (commit == null) {
        throw new WorkspaceException("Git revision does not resolve to a commit");
      }
      return commit.name();
    } catch (IOException exception) {
      throw new WorkspaceException("Unable to resolve Git revision", exception);
    }
  }

  public static List<String> listPaths(Path repositoryPath, String revision) {
    try (var repository = open(repositoryPath);
        var walk = new TreeWalk(repository)) {
      var commit = repository.parseCommit(repository.resolve(revision + "^{commit}"));
      walk.addTree(commit.getTree());
      walk.setRecursive(true);
      var paths = new ArrayList<String>();
      while (walk.next()) {
        paths.add(walk.getPathString());
      }
      return List.copyOf(paths);
    } catch (IOException exception) {
      throw new WorkspaceException("Unable to inspect Git tree", exception);
    }
  }

  public static boolean isClean(Path repositoryPath) {
    try (var repository = open(repositoryPath);
        var git = new Git(repository)) {
      return git.status().call().isClean();
    } catch (IOException | GitAPIException exception) {
      throw new WorkspaceException("Unable to inspect Git status", exception);
    }
  }

  public static Blob readBlob(
      Path repositoryPath, String revision, String relativePath, int maximumBytes) {
    if (maximumBytes < 1) {
      throw new IllegalArgumentException("maximumBytes must be positive");
    }
    try (var repository = open(repositoryPath)) {
      var commitId = repository.resolve(revision + "^{commit}");
      if (commitId == null) {
        throw new WorkspaceException("Git revision does not resolve to a commit");
      }
      var commit = repository.parseCommit(commitId);
      try (var entry = TreeWalk.forPath(repository, relativePath, commit.getTree())) {
        if (entry == null) {
          return Blob.missing();
        }
        var mode = entry.getFileMode(0);
        if (FileMode.SYMLINK.equals(mode)) {
          return Blob.link();
        }
        if (mode.getObjectType() != Constants.OBJ_BLOB) {
          return Blob.missing();
        }
        var loader = repository.open(entry.getObjectId(0), Constants.OBJ_BLOB);
        if (loader.getSize() > maximumBytes) {
          return Blob.tooLarge(loader.getSize());
        }
        return Blob.present(loader.getCachedBytes(maximumBytes));
      }
    } catch (LargeObjectException exception) {
      return Blob.tooLarge(maximumBytes + 1L);
    } catch (IOException exception) {
      throw new WorkspaceException("Unable to read Git blob", exception);
    }
  }

  public static void cloneMirror(String source, Path target) {
    try (var ignored =
        Git.cloneRepository()
            .setURI(source)
            .setDirectory(target.toFile())
            .setBare(true)
            .setMirror(true)
            .call()) {
      if (!ignored.getRepository().isBare()) {
        throw new WorkspaceException("Mirrored Git repository must be bare");
      }
    } catch (GitAPIException exception) {
      throw new WorkspaceException("Unable to clone public Git repository", exception);
    }
  }

  public static void fetchMirror(Path repositoryPath) {
    try (var repository = open(repositoryPath);
        var git = new Git(repository)) {
      git.fetch().setRemote("origin").setRemoveDeletedRefs(true).call();
    } catch (IOException | GitAPIException exception) {
      throw new WorkspaceException("Unable to update public Git repository", exception);
    }
  }

  public static void cloneWorkspace(Path source, Path target, String revision) {
    try (var git =
        Git.cloneRepository()
            .setURI(source.toUri().toString())
            .setDirectory(target.toFile())
            .setCloneAllBranches(true)
            .setNoCheckout(true)
            .call()) {
      git.checkout().setName(revision).setForced(true).call();
      removeAppleDoubleFiles(target);
    } catch (GitAPIException exception) {
      throw new WorkspaceException("Unable to create managed Git workspace", exception);
    }
  }

  public static void initializeAndCommit(
      Path directory, String authorName, String authorEmail, String message) {
    try (var git = Git.init().setDirectory(directory.toFile()).call()) {
      removeAppleDoubleFiles(directory);
      git.add().addFilepattern(".").call();
      git.commit()
          .setAllowEmpty(true)
          .setSign(false)
          .setAuthor(authorName, authorEmail)
          .setCommitter(authorName, authorEmail)
          .setMessage(message)
          .call();
      removeAppleDoubleFiles(directory);
    } catch (GitAPIException exception) {
      throw new WorkspaceException("Unable to create managed Git snapshot", exception);
    }
  }

  public static DiffSnapshot diff(Path workspace, int maximumCharacters) {
    removeAppleDoubleFiles(workspace);
    try (var repository = open(workspace);
        var git = new Git(repository)) {
      var head = repository.resolve(Constants.HEAD + "^{tree}");
      if (head == null) {
        throw new WorkspaceException("Workspace has no Git HEAD tree");
      }
      var patchBytes = new ByteArrayOutputStream();
      var numstat = new StringBuilder();
      try (var reader = repository.newObjectReader();
          var formatter = new DiffFormatter(patchBytes)) {
        var oldTree = new CanonicalTreeParser();
        oldTree.reset(reader, head);
        formatter.setRepository(repository);
        formatter.setDiffComparator(RawTextComparator.DEFAULT);
        formatter.setDetectRenames(true);
        formatter.setContext(3);
        var entries = formatter.scan(oldTree, new FileTreeIterator(repository));
        for (var entry : entries) {
          if (isPortableMetadata(displayPath(entry))) {
            continue;
          }
          var header = formatter.toFileHeader(entry);
          if (header.getPatchType() == org.eclipse.jgit.patch.FileHeader.PatchType.BINARY) {
            numstat.append("-\t-\t").append(displayPath(entry)).append('\n');
          } else {
            long additions = 0;
            long deletions = 0;
            for (var edit : header.toEditList()) {
              additions += edit.getEndB() - edit.getBeginB();
              deletions += edit.getEndA() - edit.getBeginA();
            }
            numstat
                .append(additions)
                .append('\t')
                .append(deletions)
                .append('\t')
                .append(displayPath(entry))
                .append('\n');
          }
          formatter.format(entry);
        }
      }

      var status = git.status().call();
      var statusText = porcelain(status);
      var patch = bounded(patchBytes.toString(StandardCharsets.UTF_8), maximumCharacters);
      var stats = bounded(numstat.toString(), maximumCharacters);
      var statuses = bounded(statusText, maximumCharacters);
      return new DiffSnapshot(
          patch.text(),
          stats.text(),
          statuses.text(),
          patch.truncated() || stats.truncated() || statuses.truncated(),
          status.getUntracked().stream().filter(path -> !isPortableMetadata(path)).toList());
    } catch (IOException | GitAPIException exception) {
      throw new WorkspaceException("Unable to inspect workspace changes", exception);
    }
  }

  private static Repository open(Path path) throws IOException {
    var normalized = path.toAbsolutePath().normalize();
    var builder = new FileRepositoryBuilder().readEnvironment();
    if (Files.isDirectory(normalized.resolve("objects"))
        && Files.isDirectory(normalized.resolve("refs"))) {
      builder.setGitDir(normalized.toFile());
    } else {
      builder.findGitDir(normalized.toFile());
    }
    if (builder.getGitDir() == null) {
      throw new IOException("Git repository was not found: " + normalized);
    }
    removeAppleDoubleFiles(builder.getGitDir().toPath());
    return builder.build();
  }

  /**
   * Removes macOS AppleDouble companions that can appear on ExFAT drives. They contain filesystem
   * metadata rather than project data; inside Git metadata some names still end in {@code .pack} or
   * {@code .idx}, so JGit can otherwise mistake them for real objects.
   */
  public static void removeAppleDoubleFiles(Path root) {
    if (!Files.exists(root)) {
      return;
    }
    try {
      Files.walkFileTree(
          root,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                throws IOException {
              var fileName = file.getFileName();
              if (fileName != null && fileName.toString().startsWith("._")) {
                Files.deleteIfExists(file);
              }
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exception)
                throws IOException {
              if (exception instanceof NoSuchFileException) {
                return FileVisitResult.CONTINUE;
              }
              throw exception;
            }
          });
    } catch (IOException exception) {
      throw new WorkspaceException("Unable to remove macOS metadata files", exception);
    }
  }

  private static String displayPath(DiffEntry entry) {
    return DiffEntry.DEV_NULL.equals(entry.getNewPath()) ? entry.getOldPath() : entry.getNewPath();
  }

  private static String porcelain(Status status) {
    var codes = new LinkedHashMap<String, char[]>();
    apply(codes, status.getAdded(), 0, 'A');
    apply(codes, status.getChanged(), 0, 'M');
    apply(codes, status.getRemoved(), 0, 'D');
    apply(codes, status.getModified(), 1, 'M');
    apply(codes, status.getMissing(), 1, 'D');
    for (var path : status.getUntracked()) {
      codes.put(path, new char[] {'?', '?'});
    }
    for (var path : status.getConflicting()) {
      codes.put(path, new char[] {'U', 'U'});
    }
    return codes.entrySet().stream()
        .filter(entry -> !isPortableMetadata(entry.getKey()))
        .sorted(Map.Entry.comparingByKey())
        .map(entry -> new String(entry.getValue()) + " " + entry.getKey())
        .reduce("", (left, right) -> left + right + "\n");
  }

  private static boolean isPortableMetadata(String path) {
    var fileName = Path.of(path).getFileName();
    return path.equals(".legacypilot-workspace")
        || (fileName != null && fileName.toString().startsWith("._"));
  }

  private static void apply(
      Map<String, char[]> codes, Iterable<String> paths, int index, char code) {
    for (var path : paths) {
      codes.computeIfAbsent(path, ignored -> new char[] {' ', ' '})[index] = code;
    }
  }

  private static BoundedText bounded(String value, int maximumCharacters) {
    if (value.length() <= maximumCharacters) {
      return new BoundedText(value, false);
    }
    return new BoundedText(value.substring(0, maximumCharacters), true);
  }

  public record Blob(
      boolean found, boolean symbolicLink, boolean tooLarge, long size, byte[] bytes) {
    public Blob {
      bytes = bytes.clone();
    }

    public static Blob missing() {
      return new Blob(false, false, false, 0, new byte[0]);
    }

    public static Blob link() {
      return new Blob(true, true, false, 0, new byte[0]);
    }

    public static Blob tooLarge(long size) {
      return new Blob(true, false, true, size, new byte[0]);
    }

    public static Blob present(byte[] bytes) {
      return new Blob(true, false, false, bytes.length, bytes);
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }
  }

  public record DiffSnapshot(
      String patch, String numstat, String status, boolean truncated, List<String> untrackedPaths) {
    public DiffSnapshot {
      untrackedPaths = List.copyOf(untrackedPaths);
    }
  }

  private record BoundedText(String text, boolean truncated) {}
}
