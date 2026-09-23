$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$JavaHome = Join-Path $Root "runtime\windows-x64\jdk"
$Java = Join-Path $JavaHome "bin\java.exe"
$Maven = Join-Path $Root "runtime\maven\apache-maven-3.9.16\bin\mvn.cmd"
$GitRoot = Join-Path $Root "runtime\windows-x64\git"
$Git = Join-Path $GitRoot "cmd\git.exe"
$LlamaRoot = Join-Path $Root "runtime\windows-x64\llama"
$Llama = Join-Path $LlamaRoot "llama-server.exe"
$Model = Join-Path $Root "models\deepseek-coder-v2-lite-instruct-q4_k_m.gguf"
$ServerJar = Join-Path $Root "app\legacy-pilot-server.jar"
$WebJar = Join-Path $Root "app\portable-web-server.jar"
$WebRoot = Join-Path $Root "app\web"
$DataRoot = Join-Path $Root "data"
$LogRoot = Join-Path $Root "logs"
$PidRoot = Join-Path $DataRoot "pids"
$DemoSource = Join-Path $DataRoot "banking-demo"
$MavenCache = Join-Path $Root "runtime\maven-cache"
$ModelId = "hf.co/bartowski/deepseek-coder-v2-lite-instruct-gguf:q4_k_m"
$ModelPort = 12434
$ServerPort = 8080
$WebPort = 5173
$Processes = @()

function Fail([string]$Message) {
    throw $Message
}

function Require-File([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        Fail "缺少必需文件：$Path"
    }
}

function Test-Url([string]$Url) {
    try {
        Invoke-WebRequest -UseBasicParsing -Uri $Url -TimeoutSec 2 | Out-Null
        return $true
    } catch {
        return $false
    }
}

function Wait-Url([string]$Url, [System.Diagnostics.Process]$Process, [int]$Seconds, [string]$Name) {
    for ($i = 0; $i -lt $Seconds; $i++) {
        if (Test-Url $Url) { return }
        if ($Process.HasExited) { Fail "$Name 已退出，请查看 logs 目录。" }
        Start-Sleep -Seconds 1
    }
    Fail "$Name 启动超时，请查看 logs 目录。"
}

function Start-PortableProcess(
    [string]$Executable,
    [string[]]$Arguments,
    [string]$LogName,
    [string]$WorkingDirectory
) {
    $stdout = Join-Path $LogRoot "$LogName.log"
    $stderr = Join-Path $LogRoot "$LogName-error.log"
    foreach ($argument in $Arguments) {
        if ($argument.Contains('"')) { Fail "启动参数包含不支持的双引号。" }
    }
    $argumentLine = ($Arguments | ForEach-Object { '"' + $_ + '"' }) -join ' '
    $process = Start-Process -FilePath $Executable -ArgumentList $argumentLine `
        -WorkingDirectory $WorkingDirectory -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    $script:Processes += $process
    Set-Content -LiteralPath (Join-Path $PidRoot "$LogName.pid") -Value $process.Id
    return $process
}

try {
    if (-not [Environment]::Is64BitOperatingSystem) {
        Fail "当前样品仅支持 Windows x64。"
    }

    @($Java, $Maven, $Git, $Llama, $Model, $ServerJar, $WebJar) | ForEach-Object {
        Require-File $_
    }
    @($DataRoot, $LogRoot, $PidRoot, $MavenCache) | ForEach-Object {
        New-Item -ItemType Directory -Force -Path $_ | Out-Null
    }

    foreach ($port in @($ModelPort, $ServerPort, $WebPort)) {
        if (Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue) {
            Fail "端口 $port 已被其他程序占用。"
        }
    }

    if (-not (Test-Path -LiteralPath (Join-Path $DemoSource ".git") -PathType Container)) {
        New-Item -ItemType Directory -Force -Path $DemoSource | Out-Null
        Copy-Item -Path (Join-Path $Root "sample\banking-demo\*") -Destination $DemoSource -Recurse -Force
        & $Git -C $DemoSource init -q -b main
        & $Git -C $DemoSource add -A
        & $Git -C $DemoSource -c user.name="LegacyPilot Demo" -c user.email="demo@legacypilot.local" commit -q -m "Create portable Banking Demo snapshot"
        if ($LASTEXITCODE -ne 0) { Fail "无法初始化示例项目。" }
    }
    $DemoRevision = (& $Git -C $DemoSource rev-parse HEAD).Trim()

    $env:JAVA_HOME = $JavaHome
    $env:Path = "$(Join-Path $JavaHome 'bin');$(Join-Path $GitRoot 'cmd');$env:SystemRoot\System32"
    $env:SERVER_PORT = "$ServerPort"
    $env:SPRING_PROFILES_ACTIVE = "demo"
    $env:LEGACY_PILOT_DEMO_SOURCE = $DemoSource
    $env:LEGACY_PILOT_DEMO_REVISION = $DemoRevision
    $env:LEGACY_PILOT_DATA_DIR = Join-Path $DataRoot "database"
    $env:LEGACY_PILOT_WORK_ROOT = Join-Path $DataRoot "work"
    $env:LEGACY_PILOT_AGENT_STATE_ROOT = Join-Path $DataRoot "agent"
    $env:LEGACY_PILOT_MAVEN_CACHE = $MavenCache
    $env:LEGACY_PILOT_SANDBOX_MODE = "native"
    $env:LEGACY_PILOT_NATIVE_SANDBOX_RISK_ACKNOWLEDGED = "true"
    $env:LEGACY_PILOT_MAVEN_EXECUTABLE = $Maven
    $env:LEGACY_PILOT_SANDBOX_JAVA_HOME = $JavaHome
    $env:LEGACY_PILOT_CONTEXT_TOKEN_BUDGET = "650"
    $env:LEGACY_PILOT_MAXIMUM_STEPS = "100"
    $env:LEGACY_PILOT_MAXIMUM_RETRIES = "50"
    $env:LEGACY_PILOT_MODEL_MAXIMUM_CORRECTIONS = "10"
    $env:LEGACY_PILOT_MODEL_BASE_URL = "http://127.0.0.1:$ModelPort/v1"
    $env:LEGACY_PILOT_MODEL = $ModelId

    Write-Host "[1/3] 正在从U盘加载 DeepSeek 模型……"
    $modelProcess = Start-PortableProcess $Llama @(
        "--model", $Model, "--alias", $ModelId, "--ctx-size", "8192", "--parallel", "1",
        "--host", "127.0.0.1", "--port", "$ModelPort"
    ) "model" $LlamaRoot
    Wait-Url "http://127.0.0.1:$ModelPort/v1/models" $modelProcess 300 "模型服务"

    Write-Host "[2/3] 正在启动 LegacyPilot 服务……"
    $serverProcess = Start-PortableProcess $Java @(
        "--add-modules", "jdk.incubator.vector", "-Dlegacypilot.maximum-identical-failures=50",
        "-jar", $ServerJar
    ) "server" $Root
    Wait-Url "http://127.0.0.1:$ServerPort/api/v1/demo/session" $serverProcess 120 "LegacyPilot 服务"

    Write-Host "[3/3] 正在启动 Web 工作台……"
    $webProcess = Start-PortableProcess $Java @(
        "-cp", $WebJar, "PortableWebServer", $WebRoot,
        "http://127.0.0.1:$ServerPort", "$WebPort"
    ) "web" $Root
    Wait-Url "http://127.0.0.1:$WebPort" $webProcess 30 "Web 工作台"

    Start-Process "http://127.0.0.1:$WebPort"
    Write-Host ""
    Write-Host "LegacyPilot Portable 已启动：http://127.0.0.1:$WebPort"
    Write-Host "CHANGE 编译和测试使用U盘内置 Maven，不需要 Docker。"
    Write-Host "警告：原生模式只应用于可信项目，不具备 Docker 的隔离强度。"
    Write-Host "使用完成后，在本窗口按 Ctrl+C 停止，再安全弹出U盘。"

    while ($true) {
        foreach ($process in $Processes) {
            if ($process.HasExited) { Fail "某个服务意外停止，请查看 logs 目录。" }
        }
        Start-Sleep -Seconds 2
    }
} catch {
    Write-Host ""
    Write-Host "启动失败：$($_.Exception.Message)" -ForegroundColor Red
    Write-Host "日志目录：$LogRoot"
    exit 1
} finally {
    foreach ($process in $Processes) {
        if (-not $process.HasExited) {
            & taskkill.exe /PID $process.Id /T /F 2>$null | Out-Null
        }
    }
    if (Test-Path -LiteralPath $PidRoot) {
        Set-Content -LiteralPath (Join-Path $PidRoot "stopped") -Value (Get-Date -Format o)
    }
}
