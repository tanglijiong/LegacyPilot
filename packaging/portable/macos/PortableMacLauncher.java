import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;

/** Finder-launchable controller for the Apple Silicon portable package. */
public final class PortableMacLauncher {

  private static final int MODEL_PORT = 12434;
  private static final int SERVER_PORT = 8080;
  private static final int WEB_PORT = 5173;
  private static final String MODEL_ID =
      "hf.co/bartowski/deepseek-coder-v2-lite-instruct-gguf:q4_k_m";
  private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

  private final Path root;
  private final Path javaHome;
  private final Path java;
  private final Path maven;
  private final Path llama;
  private final Path model;
  private final Path serverJar;
  private final Path webJar;
  private final Path webRoot;
  private final Path dataRoot;
  private final Path logRoot;
  private final Path pidRoot;
  private final Path demoSource;
  private final Path mavenCache;
  private final AtomicBoolean stopping = new AtomicBoolean();
  private final List<Process> processes = new ArrayList<>();
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

  private JFrame frame;
  private JLabel stateLabel;
  private JLabel detailLabel;
  private JProgressBar progress;
  private JTextArea events;
  private JButton openButton;
  private JButton stopButton;
  private volatile Process modelProcess;
  private volatile Process serverProcess;
  private volatile Process webProcess;

  private PortableMacLauncher(Path root) {
    this.root = root.toAbsolutePath().normalize();
    javaHome = this.root.resolve("runtime/macos-arm64/jdk/Contents/Home");
    java = javaHome.resolve("bin/java");
    maven = this.root.resolve("runtime/maven/apache-maven-3.9.16/bin/mvn");
    llama = this.root.resolve("runtime/macos-arm64/llama/llama");
    model = this.root.resolve("models/deepseek-coder-v2-lite-instruct-q4_k_m.gguf");
    serverJar = this.root.resolve("app/legacy-pilot-server.jar");
    webJar = this.root.resolve("app/portable-web-server.jar");
    webRoot = this.root.resolve("app/web");
    dataRoot = this.root.resolve("data");
    logRoot = this.root.resolve("logs");
    pidRoot = dataRoot.resolve("pids");
    demoSource = dataRoot.resolve("banking-demo");
    mavenCache = this.root.resolve("runtime/maven-cache");
  }

  public static void main(String[] arguments) {
    System.setProperty("apple.awt.application.name", "LegacyPilot");
    System.setProperty("apple.laf.useScreenMenuBar", "true");
    Path configuredRoot;
    try {
      configuredRoot = portableRoot();
    } catch (Exception exception) {
      JOptionPane.showMessageDialog(
          null,
          "无法确定 LegacyPilot 运行包位置。",
          "LegacyPilot 启动失败",
          JOptionPane.ERROR_MESSAGE);
      return;
    }
    var portableRoot = configuredRoot;
    SwingUtilities.invokeLater(
        () -> {
          applyMacAppearance();
          var launcher = new PortableMacLauncher(portableRoot);
          launcher.show();
          Thread.startVirtualThread(launcher::start);
        });
  }

  private static Path portableRoot() throws Exception {
    var configured = System.getProperty("legacypilot.portable.root", "");
    if (!configured.isBlank()) {
      return Path.of(configured).toAbsolutePath().normalize();
    }
    var location =
        Path.of(
                PortableMacLauncher.class
                    .getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI())
            .toAbsolutePath()
            .normalize();
    for (var candidate = location.getParent(); candidate != null; candidate = candidate.getParent()) {
      if (Files.isDirectory(candidate.resolve("models"))
          && Files.isDirectory(candidate.resolve("runtime"))
          && Files.isDirectory(candidate.resolve("app"))) {
        return candidate;
      }
    }
    throw new IOException("portable root not found");
  }

  private static void applyMacAppearance() {
    try {
      UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
    } catch (Exception ignored) {
      // Swing's cross-platform appearance remains usable.
    }
  }

  private void show() {
    frame = new JFrame("LegacyPilot Portable");
    frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
    frame.setMinimumSize(new Dimension(620, 440));
    frame.setSize(680, 500);
    frame.setLocationRelativeTo(null);
    frame.addWindowListener(
        new WindowAdapter() {
          @Override
          public void windowClosing(WindowEvent event) {
            requestStop();
          }
        });

    var title = new JLabel("LegacyPilot");
    title.setFont(title.getFont().deriveFont(Font.BOLD, 30f));
    var subtitle = new JLabel("Apple Silicon · U盘便携版");
    subtitle.setForeground(new Color(90, 90, 96));
    var heading = new JPanel(new GridLayout(0, 1, 0, 4));
    heading.setBorder(BorderFactory.createEmptyBorder(24, 24, 12, 24));
    heading.add(title);
    heading.add(subtitle);

    stateLabel = new JLabel("准备启动…");
    stateLabel.setFont(stateLabel.getFont().deriveFont(Font.BOLD, 17f));
    detailLabel = new JLabel("正在检查U盘中的运行组件");
    detailLabel.setForeground(new Color(90, 90, 96));
    progress = new JProgressBar(0, 3);
    progress.setValue(0);
    progress.setStringPainted(true);
    progress.setString("0 / 3");
    var status = new JPanel(new GridLayout(0, 1, 0, 8));
    status.setBorder(BorderFactory.createEmptyBorder(8, 24, 14, 24));
    status.add(stateLabel);
    status.add(detailLabel);
    status.add(progress);

    events = new JTextArea();
    events.setEditable(false);
    events.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
    events.setLineWrap(true);
    events.setWrapStyleWord(true);
    events.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
    var scroll = new JScrollPane(events);
    scroll.setBorder(BorderFactory.createTitledBorder("运行记录"));

    openButton = new JButton("打开工作台");
    openButton.setEnabled(false);
    openButton.addActionListener(ignored -> openWorkbench());
    var logsButton = new JButton("查看日志");
    logsButton.addActionListener(ignored -> openLogs());
    stopButton = new JButton("停止并退出");
    stopButton.addActionListener(ignored -> requestStop());
    var buttons = new JPanel();
    buttons.setBorder(BorderFactory.createEmptyBorder(12, 12, 18, 12));
    buttons.add(openButton);
    buttons.add(logsButton);
    buttons.add(stopButton);

    var top = new JPanel(new BorderLayout());
    top.add(heading, BorderLayout.NORTH);
    top.add(status, BorderLayout.CENTER);
    frame.add(top, BorderLayout.NORTH);
    frame.add(scroll, BorderLayout.CENTER);
    frame.add(buttons, BorderLayout.SOUTH);
    frame.setVisible(true);
    Runtime.getRuntime().addShutdownHook(new Thread(this::stopProcesses, "portable-shutdown"));
  }

  private void start() {
    try {
      validatePlatform();
      prepareStorage();
      validatePorts();

      update(0, "正在加载 DeepSeek 模型…", "首次加载可能需要一至数分钟");
      modelProcess = startModel();
      waitFor(
          "模型服务",
          modelProcess,
          "http://127.0.0.1:" + MODEL_PORT + "/v1/models",
          Duration.ofMinutes(5));
      update(1, "模型已就绪", "正在启动 LegacyPilot 后端");

      serverProcess = startServer();
      waitFor(
          "LegacyPilot 后端",
          serverProcess,
          "http://127.0.0.1:" + SERVER_PORT + "/api/v1/demo/session",
          Duration.ofMinutes(2));
      update(2, "后端已就绪", "正在启动图形工作台");

      webProcess = startWeb();
      waitFor(
          "Web 工作台",
          webProcess,
          "http://127.0.0.1:" + WEB_PORT,
          Duration.ofSeconds(30));
      update(3, "LegacyPilot 已启动", "所有数据和日志都保存在当前U盘");
      log("启动完成：无需系统 Git，也不需要 Docker");
      SwingUtilities.invokeLater(() -> openButton.setEnabled(true));
      openWorkbench();
      monitor();
    } catch (Exception exception) {
      fail(exception);
    }
  }

  private void validatePlatform() throws IOException {
    var os = System.getProperty("os.name", "");
    var architecture = System.getProperty("os.arch", "");
    if (!os.toLowerCase().contains("mac") || !architecture.equals("aarch64")) {
      throw new IOException("当前运行包只支持 Apple Silicon Mac（M1/M2/M3/M4 系列）。");
    }
    for (var required : List.of(java, maven, llama, model, serverJar, webJar)) {
      if (!Files.isRegularFile(required)) {
        throw new IOException("U盘缺少必需文件：" + required);
      }
    }
    if (!Files.isDirectory(webRoot)) {
      throw new IOException("U盘缺少 Web 工作台文件。");
    }
    log("Apple Silicon 环境检查通过");
  }

  private void prepareStorage() throws IOException {
    Files.createDirectories(logRoot);
    Files.createDirectories(dataRoot);
    Files.createDirectories(pidRoot);
    Files.createDirectories(mavenCache);
    if (!Files.isRegularFile(demoSource.resolve("pom.xml"))) {
      copyTree(root.resolve("sample/banking-demo"), demoSource);
    }
    log("示例项目已准备（由内置 Java Git 引擎管理）");
  }

  private static void copyTree(Path source, Path target) throws IOException {
    try (var paths = Files.walk(source)) {
      for (var path : paths.toList()) {
        var destination = target.resolve(source.relativize(path).toString());
        if (Files.isDirectory(path)) {
          Files.createDirectories(destination);
        } else {
          Files.createDirectories(destination.getParent());
          Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
  }

  private void validatePorts() throws IOException {
    for (var port : List.of(MODEL_PORT, SERVER_PORT, WEB_PORT)) {
      try (var socket = new ServerSocket()) {
        socket.setReuseAddress(false);
        socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
      } catch (IOException exception) {
        throw new IOException("端口 " + port + " 已被占用；请先关闭之前的 LegacyPilot。", exception);
      }
    }
  }

  private Process startModel() throws IOException {
    var arguments =
        List.of(
            llama.toString(),
            "serve",
            "--model",
            model.toString(),
            "--alias",
            MODEL_ID,
            "--ctx-size",
            "8192",
            "--parallel",
            "1",
            "--n-gpu-layers",
            "all",
            "--host",
            "127.0.0.1",
            "--port",
            Integer.toString(MODEL_PORT));
    return startProcess("model", arguments, Map.of());
  }

  private Process startServer() throws IOException {
    var environment = new LinkedHashMap<String, String>();
    environment.put("JAVA_HOME", javaHome.toString());
    environment.put(
        "PATH",
        javaHome.resolve("bin")
            + ":"
            + maven.getParent()
            + ":/usr/bin:/bin");
    environment.put("SERVER_PORT", Integer.toString(SERVER_PORT));
    environment.put("SPRING_PROFILES_ACTIVE", "demo");
    environment.put("LEGACY_PILOT_DEMO_SOURCE", demoSource.toString());
    environment.put("LEGACY_PILOT_DEMO_REVISION", "HEAD");
    environment.put("LEGACY_PILOT_DATA_DIR", dataRoot.resolve("database").toString());
    environment.put("LEGACY_PILOT_WORK_ROOT", dataRoot.resolve("work").toString());
    environment.put("LEGACY_PILOT_AGENT_STATE_ROOT", dataRoot.resolve("agent").toString());
    environment.put("LEGACY_PILOT_MAVEN_CACHE", mavenCache.toString());
    environment.put("LEGACY_PILOT_SANDBOX_MODE", "native");
    environment.put("LEGACY_PILOT_NATIVE_SANDBOX_RISK_ACKNOWLEDGED", "true");
    environment.put("LEGACY_PILOT_MAVEN_EXECUTABLE", maven.toString());
    environment.put("LEGACY_PILOT_SANDBOX_JAVA_HOME", javaHome.toString());
    environment.put("LEGACY_PILOT_CONTEXT_TOKEN_BUDGET", "650");
    environment.put("LEGACY_PILOT_MAXIMUM_STEPS", "100");
    environment.put("LEGACY_PILOT_MAXIMUM_RETRIES", "50");
    environment.put("LEGACY_PILOT_MODEL_MAXIMUM_CORRECTIONS", "10");
    environment.put(
        "LEGACY_PILOT_MODEL_BASE_URL", "http://127.0.0.1:" + MODEL_PORT + "/v1");
    environment.put("LEGACY_PILOT_MODEL", MODEL_ID);
    return startProcess(
        "server",
        List.of(
            java.toString(),
            "--add-modules",
            "jdk.incubator.vector",
            "-Dlegacypilot.maximum-identical-failures=50",
            "-jar",
            serverJar.toString()),
        environment);
  }

  private Process startWeb() throws IOException {
    return startProcess(
        "web",
        List.of(
            java.toString(),
            "-cp",
            webJar.toString(),
            "PortableWebServer",
            webRoot.toString(),
            "http://127.0.0.1:" + SERVER_PORT,
            Integer.toString(WEB_PORT)),
        Map.of());
  }

  private Process startProcess(String name, List<String> command, Map<String, String> environment)
      throws IOException {
    var logfile = logRoot.resolve(name + ".log");
    var builder =
        new ProcessBuilder(command)
            .directory(root.toFile())
            .redirectErrorStream(true)
            .redirectOutput(logfile.toFile());
    builder.environment().putAll(environment);
    var process = builder.start();
    synchronized (processes) {
      processes.add(process);
    }
    Files.writeString(pidRoot.resolve(name + ".pid"), Long.toString(process.pid()));
    log(name + " 进程已启动");
    return process;
  }

  private void waitFor(String name, Process process, String url, Duration timeout)
      throws IOException, InterruptedException {
    var deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline && !stopping.get()) {
      if (!process.isAlive()) {
        throw new IOException(name + " 意外退出，请查看 logs/" + processName(process) + ".log。");
      }
      if (healthy(url)) {
        log(name + " 健康检查通过");
        return;
      }
      Thread.sleep(1000);
    }
    if (stopping.get()) {
      throw new InterruptedException("启动已取消");
    }
    throw new IOException(name + " 启动超时，请查看 logs 目录。");
  }

  private boolean healthy(String url) {
    try {
      var request =
          HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(2)).GET().build();
      return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() < 500;
    } catch (Exception ignored) {
      return false;
    }
  }

  private String processName(Process process) {
    if (process == modelProcess) {
      return "model";
    }
    if (process == serverProcess) {
      return "server";
    }
    return "web";
  }

  private void monitor() throws InterruptedException, IOException {
    while (!stopping.get()) {
      for (var process : List.of(modelProcess, serverProcess, webProcess)) {
        if (process == null || !process.isAlive()) {
          throw new IOException("某个服务意外停止，请查看 logs 目录。");
        }
      }
      Thread.sleep(2000);
    }
  }

  private void update(int step, String state, String detail) {
    log(state);
    SwingUtilities.invokeLater(
        () -> {
          progress.setValue(step);
          progress.setString(step + " / 3");
          stateLabel.setText(state);
          detailLabel.setText(detail);
        });
  }

  private void log(String message) {
    var line = "[" + LocalTime.now().format(CLOCK) + "] " + message + System.lineSeparator();
    SwingUtilities.invokeLater(
        () -> {
          events.append(line);
          events.setCaretPosition(events.getDocument().getLength());
        });
  }

  private void openWorkbench() {
    try {
      Desktop.getDesktop().browse(URI.create("http://127.0.0.1:" + WEB_PORT));
    } catch (Exception exception) {
      log("无法自动打开浏览器，请访问 http://127.0.0.1:" + WEB_PORT);
    }
  }

  private void openLogs() {
    try {
      Files.createDirectories(logRoot);
      Desktop.getDesktop().open(logRoot.toFile());
    } catch (Exception exception) {
      log("无法打开日志目录：" + logRoot);
    }
  }

  private void requestStop() {
    if (!stopping.compareAndSet(false, true)) {
      return;
    }
    SwingUtilities.invokeLater(
        () -> {
          stateLabel.setText("正在安全停止…");
          detailLabel.setText("完成后即可弹出U盘");
          openButton.setEnabled(false);
          stopButton.setEnabled(false);
          progress.setIndeterminate(true);
        });
    Thread.startVirtualThread(
        () -> {
          stopProcesses();
          try {
            Files.writeString(pidRoot.resolve("stopped"), Instant.now().toString());
          } catch (IOException ignored) {
            // The drive may already be unavailable.
          }
          SwingUtilities.invokeLater(
              () -> {
                frame.dispose();
                System.exit(0);
              });
        });
  }

  private void stopProcesses() {
    List<Process> snapshot;
    synchronized (processes) {
      snapshot = List.copyOf(processes).reversed();
    }
    for (var process : snapshot) {
      process.descendants().forEach(ProcessHandle::destroy);
      process.destroy();
    }
    for (var process : snapshot) {
      try {
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
          process.descendants().forEach(ProcessHandle::destroyForcibly);
          process.destroyForcibly();
        }
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
        process.destroyForcibly();
      }
    }
  }

  private void fail(Exception exception) {
    stopProcesses();
    if (stopping.get()) {
      return;
    }
    var message = exception.getMessage();
    if (message == null || message.isBlank()) {
      message = exception.getClass().getSimpleName();
    }
    log("启动失败：" + message);
    var finalMessage = message;
    SwingUtilities.invokeLater(
        () -> {
          progress.setIndeterminate(false);
          stateLabel.setForeground(new Color(180, 35, 35));
          stateLabel.setText("启动失败");
          detailLabel.setText(finalMessage);
          stopButton.setText("退出");
        });
  }
}
