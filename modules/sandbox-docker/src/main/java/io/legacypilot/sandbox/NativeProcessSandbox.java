package io.legacypilot.sandbox;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Best-effort local process boundary for explicitly acknowledged portable deployments.
 *
 * <p>This executor deliberately does not claim container-equivalent isolation. It constrains the
 * command, environment, cache path, JVM resources, output, duration, and process lifetime, but a
 * malicious Maven build still executes with the desktop user's operating-system permissions.
 */
public final class NativeProcessSandbox implements SandboxExecutor {

  private static final Pattern SAFE_ARGUMENT = Pattern.compile("[A-Za-z0-9_.,:=@/+\\\\-]{1,512}");
  private static final Set<String> INHERITED_ENVIRONMENT =
      Set.of("SystemRoot", "WINDIR", "COMSPEC", "PATHEXT", "LANG", "LC_ALL");
  private static final String CONTAINER_CACHE = "-Dmaven.repo.local=/maven-cache";

  private final String mavenExecutable;
  private final Path javaHome;
  private final boolean windows;
  private final Boolean appleDoubleOverride;
  private final Map<String, RunningExecution> running = new ConcurrentHashMap<>();

  public NativeProcessSandbox(String mavenExecutable, Path javaHome) {
    this(mavenExecutable, javaHome, isWindows());
  }

  NativeProcessSandbox(String mavenExecutable, Path javaHome, boolean windows) {
    this(mavenExecutable, javaHome, windows, null);
  }

  NativeProcessSandbox(
      String mavenExecutable, Path javaHome, boolean windows, Boolean appleDoubleOverride) {
    if (mavenExecutable == null || mavenExecutable.isBlank()) {
      throw new IllegalArgumentException("Maven executable is required");
    }
    if (mavenExecutable.indexOf('\0') >= 0 || unsafeWindowsShellValue(mavenExecutable)) {
      throw new IllegalArgumentException("Maven executable path is unsafe");
    }
    this.mavenExecutable = mavenExecutable;
    this.javaHome = javaHome.toAbsolutePath().normalize();
    this.windows = windows;
    this.appleDoubleOverride = appleDoubleOverride;
    var javaExecutable = this.javaHome.resolve("bin").resolve(windows ? "java.exe" : "java");
    if (!Files.isRegularFile(javaExecutable, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("Java home does not contain a Java executable");
    }
  }

  @Override
  public SandboxResult execute(SandboxRequest request) {
    var executionId = request.executionId();
    var started = Instant.now();
    var appleDoubleFileSystem =
        appleDoubleOverride == null
            ? usesAppleDoubleSidecars(request.workspace())
            : appleDoubleOverride;
    if (appleDoubleFileSystem) {
      deleteAppleDoubleSidecars(request.workspace());
    }
    if (directorySize(request.workspace()) > request.limits().workspaceBytes()) {
      return result(
          executionId,
          SandboxStatus.RESOURCE_LIMIT,
          null,
          "Workspace exceeds its configured size limit",
          started,
          false);
    }

    Path temporaryRoot = null;
    try {
      var command = command(request);
      temporaryRoot = Files.createTempDirectory("legacypilot-native-");
      var processBuilder = new ProcessBuilder(command).redirectErrorStream(true);
      processBuilder.directory(request.workspace().toFile());
      configureEnvironment(
          processBuilder.environment(), request, temporaryRoot, appleDoubleFileSystem);
      var process = processBuilder.start();
      var state = new RunningExecution(process, new AtomicBoolean());
      if (running.putIfAbsent(executionId, state) != null) {
        destroyTree(process);
        return result(
            executionId,
            SandboxStatus.FAILED,
            null,
            "Execution id is already running",
            started,
            false);
      }

      try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
        var outputFuture =
            executor.submit(() -> readOutput(process, request.limits().maxOutputBytes()));
        if (!process.waitFor(request.limits().timeout().toMillis(), TimeUnit.MILLISECONDS)) {
          destroyTree(process);
          process.waitFor();
          var output = outputFuture.get();
          return result(
              executionId,
              SandboxStatus.TIMED_OUT,
              null,
              output.text(),
              started,
              output.truncated());
        }
        var output = outputFuture.get();
        var status =
            state.cancelled().get()
                ? SandboxStatus.CANCELLED
                : process.exitValue() == 0 ? SandboxStatus.SUCCESS : SandboxStatus.FAILED;
        if (directorySize(request.workspace()) > request.limits().workspaceBytes()) {
          status = SandboxStatus.RESOURCE_LIMIT;
        }
        return result(
            executionId, status, process.exitValue(), output.text(), started, output.truncated());
      } finally {
        running.remove(executionId);
      }
    } catch (IllegalArgumentException exception) {
      return result(
          executionId, SandboxStatus.FAILED, null, exception.getMessage(), started, false);
    } catch (IOException exception) {
      return result(
          executionId,
          SandboxStatus.UNAVAILABLE,
          null,
          "Unable to start the native Maven process",
          started,
          false);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      cancel(executionId);
      return result(
          executionId,
          SandboxStatus.CANCELLED,
          null,
          "Native Maven execution interrupted",
          started,
          false);
    } catch (ExecutionException exception) {
      cancel(executionId);
      return result(
          executionId,
          SandboxStatus.FAILED,
          null,
          "Unable to collect native Maven output",
          started,
          false);
    } finally {
      if (appleDoubleFileSystem) {
        deleteAppleDoubleSidecars(request.workspace());
      }
      deleteTree(temporaryRoot);
    }
  }

  @Override
  public boolean cancel(String executionId) {
    var state = running.get(executionId);
    if (state == null) {
      return false;
    }
    state.cancelled().set(true);
    destroyTree(state.process());
    return true;
  }

  @Override
  public boolean available() {
    try {
      var processBuilder = new ProcessBuilder(probeCommand()).redirectErrorStream(true);
      var environment = processBuilder.environment();
      environment.clear();
      configureBaseEnvironment(environment, null);
      var process = processBuilder.start();
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        destroyTree(process);
        return false;
      }
      try (var stream = process.getInputStream()) {
        stream.transferTo(OutputStream.nullOutputStream());
      }
      return process.exitValue() == 0;
    } catch (IOException exception) {
      return false;
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  List<String> command(SandboxRequest request) {
    if (!Files.isDirectory(request.workspace(), LinkOption.NOFOLLOW_LINKS)
        || Files.isSymbolicLink(request.workspace())) {
      throw new IllegalArgumentException("Workspace must be a real directory");
    }
    if (!"mvn".equals(request.command().getFirst())) {
      throw new IllegalArgumentException("Native sandbox only permits the Maven executable");
    }
    if (request.phase() == SandboxPhase.EXECUTION && !request.command().contains("--offline")) {
      throw new IllegalArgumentException("Native Maven execution must be offline");
    }

    var arguments = new ArrayList<String>();
    for (var argument : request.command().subList(1, request.command().size())) {
      if (!SAFE_ARGUMENT.matcher(argument).matches()) {
        throw new IllegalArgumentException("Native Maven argument is unsafe");
      }
      if (CONTAINER_CACHE.equals(argument)) {
        arguments.add(nativeCacheArgument(request.dependencyCache()));
      } else {
        arguments.add(argument);
      }
    }
    if (request.dependencyCache() != null
        && arguments.stream().noneMatch(value -> value.startsWith("-Dmaven.repo.local="))) {
      throw new IllegalArgumentException("Managed Maven cache argument is required");
    }
    return processCommand(arguments);
  }

  private String nativeCacheArgument(Path cache) {
    if (cache == null
        || !Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)
        || Files.isSymbolicLink(cache)) {
      throw new IllegalArgumentException("Managed Maven cache is unavailable");
    }
    var normalized = cache.toAbsolutePath().normalize().toString();
    if (windows && unsafeWindowsShellValue(normalized)) {
      throw new IllegalArgumentException("Managed Maven cache path is unsafe");
    }
    return "-Dmaven.repo.local=" + normalized;
  }

  private List<String> probeCommand() {
    return processCommand(List.of("--version"));
  }

  private List<String> processCommand(List<String> arguments) {
    if (!windows || !(mavenExecutable.endsWith(".cmd") || mavenExecutable.endsWith(".bat"))) {
      var command = new ArrayList<String>();
      command.add(mavenExecutable);
      command.addAll(arguments);
      return List.copyOf(command);
    }
    var commandLine = new StringBuilder(quoteWindows(mavenExecutable));
    arguments.forEach(argument -> commandLine.append(' ').append(quoteWindows(argument)));
    var commandProcessor =
        System.getenv().getOrDefault("COMSPEC", "C:\\Windows\\System32\\cmd.exe");
    return List.of(commandProcessor, "/d", "/s", "/c", commandLine.toString());
  }

  private void configureEnvironment(
      Map<String, String> environment,
      SandboxRequest request,
      Path temporaryRoot,
      boolean appleDoubleFileSystem) {
    environment.clear();
    configureBaseEnvironment(environment, temporaryRoot);
    var maximumMegabytes = Math.max(64, request.limits().memoryBytes() / (1024 * 1024));
    var activeProcessors = Math.max(1, (int) Math.floor(request.limits().cpus()));
    var surefireExclusion = appleDoubleFileSystem ? " -Dsurefire.excludes=**/._*" : "";
    environment.put(
        "MAVEN_OPTS",
        "-Xmx"
            + maximumMegabytes
            + "m -XX:ActiveProcessorCount="
            + activeProcessors
            + surefireExclusion);
    if (appleDoubleFileSystem) {
      environment.put("COPYFILE_DISABLE", "1");
      environment.put("COPY_EXTENDED_ATTRIBUTES_DISABLE", "1");
    }
  }

  private void configureBaseEnvironment(Map<String, String> environment, Path temporaryRoot) {
    var inherited = System.getenv();
    INHERITED_ENVIRONMENT.forEach(
        name -> {
          var value = inherited.get(name);
          if (value != null && !value.isBlank()) {
            environment.put(name, value);
          }
        });
    environment.put("JAVA_HOME", javaHome.toString());
    var separator = windows ? ";" : ":";
    var systemPath = windows ? windowsSystemPath(inherited) : "/usr/bin:/bin";
    environment.put("PATH", javaHome.resolve("bin") + separator + systemPath);
    if (temporaryRoot != null) {
      var temporary = temporaryRoot.toString();
      environment.put(windows ? "USERPROFILE" : "HOME", temporary);
      environment.put("TMP", temporary);
      environment.put("TEMP", temporary);
      environment.put("TMPDIR", temporary);
    }
  }

  private static String windowsSystemPath(Map<String, String> environment) {
    var systemRoot =
        environment.getOrDefault("SystemRoot", environment.getOrDefault("WINDIR", "C:\\Windows"));
    return Path.of(systemRoot, "System32").toString();
  }

  private static String quoteWindows(String value) {
    if (unsafeWindowsShellValue(value) || value.indexOf('"') >= 0) {
      throw new IllegalArgumentException("Windows command value is unsafe");
    }
    return '"' + value + '"';
  }

  private static boolean unsafeWindowsShellValue(String value) {
    return value.chars().anyMatch(character -> "&|<>^%!\r\n".indexOf(character) >= 0);
  }

  private static void destroyTree(Process process) {
    process.descendants().sorted(Comparator.reverseOrder()).forEach(ProcessHandle::destroyForcibly);
    process.destroyForcibly();
  }

  private static Output readOutput(Process process, int maximumBytes) throws IOException {
    var output = new byte[maximumBytes];
    var total = 0;
    var truncated = false;
    try (var stream = process.getInputStream()) {
      int value;
      while ((value = stream.read()) >= 0) {
        if (total < maximumBytes) {
          output[total++] = (byte) value;
        } else {
          truncated = true;
        }
      }
    }
    return new Output(new String(output, 0, total, StandardCharsets.UTF_8), truncated);
  }

  private static boolean usesAppleDoubleSidecars(Path root) {
    try {
      var type = Files.getFileStore(root).type();
      return "exfat".equalsIgnoreCase(type) || "msdos".equalsIgnoreCase(type);
    } catch (IOException exception) {
      return false;
    }
  }

  private static void deleteAppleDoubleSidecars(Path root) {
    try (var paths = Files.walk(root)) {
      paths
          .filter(path -> String.valueOf(path.getFileName()).startsWith("._"))
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // Surefire exclusion remains a fallback when a sidecar cannot be removed.
                }
              });
    } catch (IOException ignored) {
      // Surefire exclusion remains a fallback when the workspace cannot be traversed.
    }
  }

  private static long directorySize(Path root) {
    try (var paths = Files.walk(root)) {
      return paths
          .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
          .mapToLong(NativeProcessSandbox::fileSize)
          .sum();
    } catch (IOException exception) {
      throw new IllegalArgumentException("Unable to measure workspace size", exception);
    }
  }

  private static long fileSize(Path path) {
    try {
      return Files.size(path);
    } catch (IOException exception) {
      throw new IllegalArgumentException("Unable to measure workspace file", exception);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      paths
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // Temporary files are best-effort cleanup only.
                }
              });
    } catch (IOException ignored) {
      // Temporary files are best-effort cleanup only.
    }
  }

  private static SandboxResult result(
      String executionId,
      SandboxStatus status,
      Integer exitCode,
      String output,
      Instant started,
      boolean truncated) {
    return new SandboxResult(
        executionId,
        status,
        exitCode,
        redact(output),
        Duration.between(started, Instant.now()),
        truncated);
  }

  private static String redact(String output) {
    return output.replaceAll(
        "(?i)(token|password|secret|api[_-]?key)(\\s*[:=]\\s*)[^\\s]+", "$1$2[REDACTED]");
  }

  private static boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
  }

  private record Output(String text, boolean truncated) {}

  private record RunningExecution(Process process, AtomicBoolean cancelled) {}
}
