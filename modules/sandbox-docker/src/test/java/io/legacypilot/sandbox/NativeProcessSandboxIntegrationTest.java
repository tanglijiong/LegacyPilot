package io.legacypilot.sandbox;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NativeProcessSandboxIntegrationTest {

  @Test
  void runsBankingTestsOfflineWithARealPortableToolchain() throws Exception {
    var maven = System.getenv("LEGACY_PILOT_NATIVE_MAVEN_EXECUTABLE");
    var cache = System.getenv("LEGACY_PILOT_NATIVE_MAVEN_CACHE");
    assumeTrue(maven != null && Files.isRegularFile(Path.of(maven)), "Portable Maven is not set");
    assumeTrue(cache != null && Files.isDirectory(Path.of(cache)), "Portable cache is not set");

    var javaHome =
        Path.of(
            System.getenv()
                .getOrDefault("LEGACY_PILOT_NATIVE_JAVA_HOME", System.getProperty("java.home")));
    var fixture =
        Path.of(
                System.getenv()
                    .getOrDefault("LEGACY_PILOT_NATIVE_FIXTURE", "../../samples/banking-demo"))
            .toAbsolutePath()
            .normalize();
    var sandbox = new NativeProcessSandbox(maven, javaHome);
    assumeTrue(sandbox.available(), "Portable Maven is not available");

    var result =
        sandbox.execute(
            new SandboxRequest(
                "native-integration",
                "unused",
                fixture,
                Path.of(cache),
                List.of(
                    "mvn",
                    "--batch-mode",
                    "--no-transfer-progress",
                    "--offline",
                    "-Dmaven.repo.local=/maven-cache",
                    "test"),
                Map.of(),
                SandboxLimits.safeDefaults()));

    assertTrue(result.successful(), result.output());
    if ("exfat".equalsIgnoreCase(Files.getFileStore(fixture).type())) {
      try (var paths = Files.walk(fixture)) {
        assertTrue(
            paths.noneMatch(path -> path.getFileName().toString().startsWith("._")),
            "AppleDouble sidecars should be removed after execution");
      }
    }
  }
}
