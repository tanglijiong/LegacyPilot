package io.legacypilot.workspace;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitRepositoryAccessTest {

  @TempDir Path temporaryDirectory;

  @Test
  void readsTreesAndReportsTrackedAndUntrackedChanges() throws Exception {
    var repository = temporaryDirectory.resolve("repository");
    Files.createDirectories(repository.resolve("nested"));
    Files.writeString(repository.resolve("tracked.txt"), "before\n");
    GitRepositoryAccess.initializeAndCommit(
        repository, "LegacyPilot Test", "test@example.invalid", "initial");

    var revision = GitRepositoryAccess.resolveCommit(repository, "HEAD");
    assertEquals(40, revision.length());
    assertEquals(
        repository.toRealPath(), GitRepositoryAccess.findWorkTree(repository).orElseThrow());
    assertEquals(
        repository.toRealPath(),
        GitRepositoryAccess.findWorkTree(repository.resolve("nested")).orElseThrow());
    assertTrue(GitRepositoryAccess.isClean(repository));
    assertTrue(GitRepositoryAccess.listPaths(repository, revision).contains("tracked.txt"));

    var packDirectory = repository.resolve(".git/objects/pack");
    Files.createDirectories(packDirectory);
    var appleDoublePack = packDirectory.resolve("._pack-corrupt.pack");
    var appleDoubleIndex = packDirectory.resolve("._pack-corrupt.idx");
    Files.write(appleDoublePack, new byte[] {0, 1, 2});
    Files.write(appleDoubleIndex, new byte[] {0, 1, 2});
    assertEquals(revision, GitRepositoryAccess.resolveCommit(repository, "HEAD"));
    assertFalse(Files.exists(appleDoublePack));
    assertFalse(Files.exists(appleDoubleIndex));

    var blob = GitRepositoryAccess.readBlob(repository, revision, "tracked.txt", 100);
    assertTrue(blob.found());
    assertFalse(blob.symbolicLink());
    assertFalse(blob.tooLarge());
    assertArrayEquals("before\n".getBytes(StandardCharsets.UTF_8), blob.bytes());
    assertFalse(GitRepositoryAccess.readBlob(repository, revision, "missing.txt", 100).found());
    assertTrue(GitRepositoryAccess.readBlob(repository, revision, "tracked.txt", 2).tooLarge());
    assertThrows(
        IllegalArgumentException.class,
        () -> GitRepositoryAccess.readBlob(repository, revision, "tracked.txt", 0));

    Files.writeString(repository.resolve("tracked.txt"), "after\n");
    Files.writeString(repository.resolve("new.txt"), "one\ntwo\n");
    Files.writeString(repository.resolve(".legacypilot-workspace"), "run\n");
    Files.write(repository.resolve("._new.txt"), new byte[] {0, 1, 2});
    var changes = GitRepositoryAccess.diff(repository, 1024 * 1024);
    assertTrue(changes.patch().contains("+after"));
    assertTrue(changes.numstat().contains("tracked.txt"));
    assertTrue(changes.status().contains("tracked.txt"));
    assertTrue(changes.status().contains("new.txt"));
    assertFalse(changes.status().contains(".legacypilot-workspace"));
    assertFalse(changes.status().contains("._new.txt"));
    assertTrue(changes.untrackedPaths().contains("new.txt"));
    assertFalse(changes.untrackedPaths().contains(".legacypilot-workspace"));
    assertFalse(changes.untrackedPaths().contains("._new.txt"));
    assertFalse(changes.truncated());
    assertTrue(GitRepositoryAccess.diff(repository, 4).truncated());
    assertFalse(GitRepositoryAccess.isClean(repository));

    assertTrue(GitRepositoryAccess.findWorkTree(temporaryDirectory.resolve("missing")).isEmpty());
    assertThrows(
        WorkspaceException.class,
        () -> GitRepositoryAccess.resolveCommit(repository, "does-not-exist"));
    assertThrows(
        WorkspaceException.class,
        () -> GitRepositoryAccess.diff(temporaryDirectory.resolve("missing"), 1024));
  }

  @Test
  void clonesAndRefreshesABareMirrorWithoutNativeGit() throws Exception {
    var source = temporaryDirectory.resolve("source");
    Files.createDirectories(source);
    Files.writeString(source.resolve("first.txt"), "first\n");
    GitRepositoryAccess.initializeAndCommit(
        source, "LegacyPilot Test", "test@example.invalid", "first");
    var firstRevision = GitRepositoryAccess.resolveCommit(source, "HEAD");
    var mirror = temporaryDirectory.resolve("mirror.git");

    GitRepositoryAccess.cloneMirror(source.toUri().toString(), mirror);
    assertEquals(firstRevision, GitRepositoryAccess.resolveCommit(mirror, "HEAD"));

    Files.writeString(source.resolve("second.txt"), "second\n");
    try (var git = Git.open(source.toFile())) {
      git.add().addFilepattern("second.txt").call();
      git.commit()
          .setAuthor("LegacyPilot Test", "test@example.invalid")
          .setCommitter("LegacyPilot Test", "test@example.invalid")
          .setMessage("second")
          .call();
    }
    var secondRevision = GitRepositoryAccess.resolveCommit(source, "HEAD");
    GitRepositoryAccess.fetchMirror(mirror);

    assertEquals(secondRevision, GitRepositoryAccess.resolveCommit(mirror, "HEAD"));
    assertTrue(GitRepositoryAccess.listPaths(mirror, "HEAD").contains("second.txt"));
  }
}
