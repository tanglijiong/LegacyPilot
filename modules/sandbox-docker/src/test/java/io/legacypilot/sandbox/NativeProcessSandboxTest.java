package io.legacypilot.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NativeProcessSandboxTest {

  @TempDir Path temporary;

  @Test
  void runsOnlyOfflineMavenWithManagedCacheAndSanitizedEnvironment() throws Exception {
    assumeFalse(isWindows());
    var executable =
        fakeMaven(
            """
            #!/bin/sh
            echo "ARGS=$*"
            echo "JAVA_HOME=$JAVA_HOME"
            if [ -z "$LEGACY_PILOT_UNSAFE" ]; then echo "UNSAFE=unset"; fi
            """);
    var workspace = Files.createDirectory(temporary.resolve("workspace"));
    var cache = Files.createDirectory(temporary.resolve("cache"));
    var sandbox = new NativeProcessSandbox(executable.toString(), javaHome());
    var request = request("native-ok", workspace, cache, Duration.ofSeconds(5));

    var result = sandbox.execute(request);

    assertEquals(SandboxStatus.SUCCESS, result.status());
    assertTrue(result.output().contains("--offline"));
    assertTrue(result.output().contains("-Dmaven.repo.local=" + cache.toAbsolutePath()));
    assertTrue(result.output().contains("JAVA_HOME=" + javaHome()));
    assertTrue(result.output().contains("UNSAFE=unset"));
    assertTrue(sandbox.available());
  }

  @Test
  void rejectsNonMavenOnlineAndUnsafeCommands() throws Exception {
    assumeFalse(isWindows());
    var executable = fakeMaven("#!/bin/sh\nexit 0\n");
    var workspace = Files.createDirectory(temporary.resolve("workspace"));
    var cache = Files.createDirectory(temporary.resolve("cache"));
    var sandbox = new NativeProcessSandbox(executable.toString(), javaHome());

    var nonMaven =
        new SandboxRequest(
            "bad-command",
            "unused",
            workspace,
            cache,
            List.of("sh", "--offline"),
            Map.of(),
            limits(Duration.ofSeconds(2)));
    assertEquals(SandboxStatus.FAILED, sandbox.execute(nonMaven).status());

    var online =
        new SandboxRequest(
            "online",
            "unused",
            workspace,
            cache,
            List.of("mvn", "compile"),
            Map.of(),
            limits(Duration.ofSeconds(2)));
    assertTrue(sandbox.execute(online).output().contains("must be offline"));

    var injection =
        new SandboxRequest(
            "injection",
            "unused",
            workspace,
            cache,
            List.of("mvn", "--offline", "compile;touch-bad"),
            Map.of(),
            limits(Duration.ofSeconds(2)));
    assertTrue(sandbox.execute(injection).output().contains("argument is unsafe"));
  }

  @Test
  void enforcesTimeout() throws Exception {
    assumeFalse(isWindows());
    var executable =
        fakeMaven(
            """
            #!/bin/sh
            sleep 5
            """);
    var workspace = Files.createDirectory(temporary.resolve("workspace"));
    var cache = Files.createDirectory(temporary.resolve("cache"));
    var sandbox = new NativeProcessSandbox(executable.toString(), javaHome());

    var result = sandbox.execute(request("timeout", workspace, cache, Duration.ofMillis(200)));

    assertEquals(SandboxStatus.TIMED_OUT, result.status());
    assertFalse(sandbox.cancel("missing"));
  }

  @Test
  void truncatesOutput() throws Exception {
    assumeFalse(isWindows());
    var executable =
        fakeMaven(
            """
            #!/bin/sh
            i=0
            while [ "$i" -lt 5000 ]; do echo 0123456789; i=$((i + 1)); done
            """);
    var workspace = Files.createDirectory(temporary.resolve("workspace"));
    var cache = Files.createDirectory(temporary.resolve("cache"));
    var sandbox = new NativeProcessSandbox(executable.toString(), javaHome());

    var result = sandbox.execute(request("output", workspace, cache, Duration.ofSeconds(5)));

    assertEquals(SandboxStatus.SUCCESS, result.status());
    assertTrue(result.outputTruncated());
    assertTrue(result.output().length() <= 1024);
  }

  @Test
  void handlesAppleDoubleSidecarsOnPortableFileSystems() throws Exception {
    assumeFalse(isWindows());
    var executable =
        fakeMaven(
            """
            #!/bin/sh
            echo "MAVEN_OPTS=$MAVEN_OPTS"
            echo "COPYFILE_DISABLE=$COPYFILE_DISABLE"
            touch ._generated-during-build
            """);
    var workspace = Files.createDirectory(temporary.resolve("workspace"));
    var cache = Files.createDirectory(temporary.resolve("cache"));
    Files.writeString(workspace.resolve("._copied-before-build"), "metadata");
    var sandbox = new NativeProcessSandbox(executable.toString(), javaHome(), false, true);

    var result = sandbox.execute(request("apple-double", workspace, cache, Duration.ofSeconds(5)));

    assertEquals(SandboxStatus.SUCCESS, result.status());
    assertTrue(result.output().contains("-Dsurefire.excludes=**/._*"));
    assertTrue(result.output().contains("COPYFILE_DISABLE=1"));
    assertFalse(Files.exists(workspace.resolve("._copied-before-build")));
    assertFalse(Files.exists(workspace.resolve("._generated-during-build")));
  }

  @Test
  void buildsAQuotedWindowsCommandForTheBundledMavenScript() throws IOException {
    var javaHome = Files.createDirectories(temporary.resolve("jdk"));
    var javaBinary = Files.createDirectories(javaHome.resolve("bin")).resolve("java.exe");
    Files.writeString(javaBinary, "placeholder");
    var workspace = Files.createDirectory(temporary.resolve("workspace"));
    var cache = Files.createDirectory(temporary.resolve("cache"));
    var sandbox =
        new NativeProcessSandbox("E:\\LegacyPilot Portable\\maven\\bin\\mvn.cmd", javaHome, true);

    var command = sandbox.command(request("windows", workspace, cache, Duration.ofSeconds(2)));

    assertTrue(command.getLast().contains("\"E:\\LegacyPilot Portable\\maven\\bin\\mvn.cmd\""));
    assertTrue(command.getLast().contains("-Dmaven.repo.local="));
    assertTrue(command.getLast().contains("--offline"));
  }

  private Path fakeMaven(String contents) throws IOException {
    var executable = temporary.resolve("fake-mvn");
    Files.writeString(executable, contents);
    Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
    return executable;
  }

  private static SandboxRequest request(String id, Path workspace, Path cache, Duration timeout) {
    return new SandboxRequest(
        id,
        "unused",
        workspace,
        cache,
        List.of("mvn", "--batch-mode", "--offline", "-Dmaven.repo.local=/maven-cache", "compile"),
        Map.of("LEGACY_PILOT_UNSAFE", "must-not-leak"),
        limits(timeout));
  }

  private static SandboxLimits limits(Duration timeout) {
    return new SandboxLimits(1, 64L * 1024 * 1024, 16, 1024 * 1024, 1024 * 1024, timeout, 1024);
  }

  private static Path javaHome() {
    return Path.of(System.getProperty("java.home")).toAbsolutePath().normalize();
  }

  private static boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
  }
}
