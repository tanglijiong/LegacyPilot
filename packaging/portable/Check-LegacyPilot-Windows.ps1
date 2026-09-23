$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$Java = Join-Path $Root "runtime\windows-x64\jdk\bin\java.exe"
$Maven = Join-Path $Root "runtime\maven\apache-maven-3.9.16\bin\mvn.cmd"
$Git = Join-Path $Root "runtime\windows-x64\git\cmd\git.exe"
$Llama = Join-Path $Root "runtime\windows-x64\llama\llama-server.exe"
$Model = Join-Path $Root "models\deepseek-coder-v2-lite-instruct-q4_k_m.gguf"
$ExpectedModelSha = "603bd3f8a0281d16571da7c08bd661ee17ff0d1be6fcbd1b42242da257ef0bb8"

Write-Host "LegacyPilot Portable Windows x64 样品检查"
Write-Host "位置：$Root"

$failed = $false
foreach ($path in @($Java, $Maven, $Git, $Llama, $Model)) {
    if (Test-Path -LiteralPath $path -PathType Leaf) {
        Write-Host "通过  $path"
    } else {
        Write-Host "缺失  $path" -ForegroundColor Red
        $failed = $true
    }
}

if (-not $failed) {
    $actualModelSha = (Get-FileHash -Algorithm SHA256 -LiteralPath $Model).Hash.ToLowerInvariant()
    if ($actualModelSha -eq $ExpectedModelSha) {
        Write-Host "模型完整性：通过"
    } else {
        Write-Host "模型完整性：失败" -ForegroundColor Red
        $failed = $true
    }
}

foreach ($url in @(
    "http://127.0.0.1:12434/v1/models",
    "http://127.0.0.1:8080/api/v1/demo/session",
    "http://127.0.0.1:5173"
)) {
    try {
        Invoke-WebRequest -UseBasicParsing -Uri $url -TimeoutSec 2 | Out-Null
        Write-Host "正常  $url"
    } catch {
        Write-Host "未启动  $url"
    }
}

if ($failed) { exit 1 }
