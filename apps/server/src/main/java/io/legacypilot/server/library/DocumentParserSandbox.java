package io.legacypilot.server.library;

import java.io.File;
import java.io.IOException;
import java.net.JarURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** A fixed parser classpath, isolated input copy and a bounded, killable process per import. */
public final class DocumentParserSandbox implements AutoCloseable {
  private static final List<String> LIBRARIES =
      List.of(
          "org/apache/poi/xwpf/usermodel/XWPFDocument.class",
          "org/apache/poi/POIDocument.class",
          "org/openxmlformats/schemas/wordprocessingml/x2006/main/CTDocument1.class",
          "org/apache/xmlbeans/XmlObject.class",
          "org/apache/commons/compress/archivers/zip/ZipFile.class",
          "org/apache/commons/io/IOUtils.class",
          "org/apache/commons/collections4/MultiValuedMap.class",
          "org/apache/commons/codec/binary/Base64.class",
          "org/apache/commons/math3/linear/RealMatrix.class",
          "com/graphbuilder/curve/Curve.class",
          "org/apache/logging/log4j/LogManager.class",
          "org/apache/pdfbox/Loader.class",
          "org/apache/pdfbox/io/RandomAccessRead.class",
          "org/apache/fontbox/FontBoxFont.class",
          "org/apache/commons/logging/LogFactory.class");

  private final Path root;
  private final java.time.Duration maximumDuration;
  private final Set<Process> processes = ConcurrentHashMap.newKeySet();
  private Path runtime;

  public DocumentParserSandbox(Path root) {
    this(root, java.time.Duration.ofSeconds(30));
  }

  DocumentParserSandbox(Path root, java.time.Duration maximumDuration) {
    if (maximumDuration.isZero()
        || maximumDuration.isNegative()
        || maximumDuration.compareTo(java.time.Duration.ofSeconds(30)) > 0) {
      throw new IllegalArgumentException("Parser duration must be in (0,30s]");
    }
    this.root = root;
    this.maximumDuration = maximumDuration;
  }

  public static boolean richFormat(String filename) {
    var lower = filename.toLowerCase(java.util.Locale.ROOT);
    return lower.endsWith(".pdf") || lower.endsWith(".docx");
  }

  public DocumentParserWorker.Extraction parse(Path original, String filename, String sandbox) {
    boolean isolated =
        Files.isExecutable(Path.of(sandbox)) && System.getProperty("os.name").startsWith("Mac");
    if (richFormat(filename) && !isolated) {
      throw new IllegalStateException("当前环境缺少已验证的受限解析环境，暂不能导入 Word/PDF");
    }
    Path temp = null;
    Process process = null;
    try {
      var parser = runtime();
      temp = Files.createTempDirectory(root, "parse-");
      var input = temp.resolve("input");
      Files.copy(original, input);
      var output = temp.resolve("output");
      var warnings = temp.resolve("warnings");
      var error = temp.resolve("error");
      var javaHome = Path.of(System.getProperty("java.home")).toRealPath();
      var java = javaHome.resolve("bin/java").toString();
      var command = new ArrayList<String>();
      if (isolated) {
        command.addAll(List.of(sandbox, "-p", profile(temp, parser, javaHome)));
      }
      command.addAll(
          List.of(
              java,
              "-Xmx256m",
              "-XX:MaxDirectMemorySize=64m",
              "-Xss512k",
              "-Djava.io.tmpdir=" + temp,
              "-Duser.home=" + temp,
              "-Djava.awt.headless=true",
              "-cp",
              parser.resolve("classes") + File.pathSeparator + parser.resolve("jars/*"),
              DocumentParserWorker.class.getName(),
              input.toString(),
              output.toString(),
              warnings.toString(),
              filename,
              error.toString()));
      process =
          new ProcessBuilder(command)
              .directory(temp.toFile())
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start();
      processes.add(process);
      if (!process.waitFor(maximumDuration.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new IllegalArgumentException("解析超时（最多 30 秒），请缩小文档");
      }
      if (Files.exists(error)) {
        if (Files.size(error) > 4096) {
          throw new IllegalStateException("解析错误记录超出上限");
        }
        throw new IllegalArgumentException(reason(Files.readString(error)));
      }
      if (process.exitValue() != 0
          || !Files.exists(output)
          || Files.size(output) > 2_000_000
          || !Files.exists(warnings)
          || Files.size(warnings) > 8192) {
        throw new IllegalStateException("独立解析进程失败，请检查 Java 与解析沙箱环境");
      }
      return new DocumentParserWorker.Extraction(
          Files.readString(output, StandardCharsets.UTF_8),
          Files.readAllLines(warnings, StandardCharsets.UTF_8));
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("解析已中断", failure);
    } catch (IOException failure) {
      throw new IllegalStateException("资料原件或解析运行环境不可读取", failure);
    } finally {
      if (process != null) {
        terminate(process);
        processes.remove(process);
      }
      remove(temp);
    }
  }

  private synchronized Path runtime() throws IOException {
    if (runtime != null) {
      return runtime;
    }
    var prepared = Files.createTempDirectory(root, "parser-runtime-");
    try {
      var classes = new ArrayList<Class<?>>();
      classes.add(DocumentParserWorker.class);
      classes.addAll(List.of(DocumentParserWorker.class.getDeclaredClasses()));
      for (var type : classes) {
        var name = type.getName().replace('.', '/') + ".class";
        var target = prepared.resolve("classes").resolve(name);
        var parent = target.getParent();
        if (parent == null) {
          throw new IOException("Parser class directory unavailable");
        }
        Files.createDirectories(parent);
        try (var stream = type.getClassLoader().getResourceAsStream(name)) {
          if (stream == null) {
            throw new IOException("Parser bytecode unavailable");
          }
          Files.copy(stream, target);
        }
      }
      Files.createDirectory(prepared.resolve("jars"));
      for (int i = 0; i < LIBRARIES.size(); i++) {
        var resource = getClass().getClassLoader().getResource(LIBRARIES.get(i));
        if (resource == null || !(resource.openConnection() instanceof JarURLConnection jar)) {
          throw new IOException("Parser dependency unavailable: " + LIBRARIES.get(i));
        }
        try (var stream = jar.getJarFileURL().openStream()) {
          Files.copy(stream, prepared.resolve("jars/dependency-" + i + ".jar"));
        }
      }
      runtime = prepared;
      return prepared;
    } finally {
      if (runtime == null) {
        remove(prepared);
      }
    }
  }

  private static String profile(Path temp, Path runtime, Path javaHome) {
    var readable = new StringBuilder("(require-any (literal \"/\")");
    for (var path :
        List.of(
            temp.toString(),
            runtime.toString(),
            javaHome.toString(),
            "/System",
            "/usr/lib",
            "/usr/share",
            "/Library/Fonts",
            "/private/etc",
            "/private/var/db",
            "/dev")) {
      readable.append(" (subpath \"").append(quoted(path)).append("\")");
    }
    readable.append(')');
    return "(version 1)(allow default)(deny network*)(deny process-fork)"
        + "(deny file-read-data (require-not "
        + readable
        + "))"
        + "(deny file-write* (require-not (subpath \""
        + quoted(temp.toString())
        + "\")))"
        + "(deny file-write* (literal \""
        + quoted(temp.resolve("input").toString())
        + "\"))";
  }

  private static String quoted(String value) {
    return value.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  private static String reason(String code) {
    if (code.startsWith("PDF_NO_TEXT_PAGES:")) {
      return "PDF 以下页面无可抽取文本（可能为扫描页或空白页）：" + code.substring(18) + "；请提供文本版本，当前不支持 OCR，未发布不完整版本";
    }
    return switch (code) {
      case "INVALID_UTF8" -> "文档不是有效 UTF-8，请转换编码后重新上传";
      case "TEXT_LIMIT" -> "抽取文本超过 50 万字符上限";
      case "RESOURCE_LIMIT" -> "文档解析资源超限，请缩小或拆分文档";
      case "EMPTY_TEXT" -> "文档没有可使用的文本";
      case "FILE_LIMIT" -> "单文件超过 10 MiB 上限";
      case "PDF_ENCRYPTED" -> "PDF 已加密或禁止文本抽取，请提供未加密且允许抽取的版本";
      case "PDF_PAGE_LIMIT" -> "PDF 超过 300 页上限，请拆分文件";
      case "DOCX_ARCHIVE_LIMIT" -> "Word 压缩包超过 1000 项、10 层路径、单项 16 MiB 或展开 32 MiB 限制";
      case "DOCX_ACTIVE_CONTENT" -> "Word 含宏或嵌入对象，请移除后另存为纯 DOCX";
      case "DOCX_EXTERNAL_XML" -> "Word 含不支持的 XML 实体或外部定义，请另存为标准 DOCX";
      case "DOCX_UNSUPPORTED_STRUCTURE" -> "Word 含修订、文本框或外部正文，请接受修订并转换为普通正文后导入";
      case "DOCX_NESTED_TABLE" -> "Word 含嵌套表格，无法可靠抽取，请转换为普通表格";
      default -> "文档格式损坏或不受支持，请检查原件并另存为标准 DOCX 或文本 PDF";
    };
  }

  private static void terminate(Process process) {
    if (!process.isAlive()) {
      return;
    }
    process.descendants().forEach(child -> child.destroyForcibly());
    process.destroyForcibly();
    boolean interrupted = Thread.interrupted();
    try {
      while (true) {
        try {
          if (!process.waitFor(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("解析进程终止失败，不能释放解析资源");
          }
          break;
        } catch (InterruptedException failure) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static void remove(Path directory) {
    if (directory == null) {
      return;
    }
    try (var paths = Files.walk(directory)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (IOException ignored) {
      // The owning service may be stopping; stale bounded temporary files can be removed later.
    }
  }

  @Override
  public synchronized void close() {
    processes.forEach(DocumentParserSandbox::terminate);
    remove(runtime);
    runtime = null;
  }
}
