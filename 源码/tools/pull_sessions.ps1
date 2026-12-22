param(
    [string]$Adb = "",
    [string]$Destination = ""
)

$ErrorActionPreference = "Stop"
if (-not $Adb) {
    $Adb = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
}
$projectRoot = Split-Path $PSScriptRoot -Parent
if (-not $Destination) {
    $Destination = Join-Path $projectRoot "collected"
}
if (-not (Test-Path -LiteralPath $Adb)) {
    throw "找不到 adb：$Adb"
}

New-Item -ItemType Directory -Force -Path $Destination | Out-Null
Write-Host "等待平板..."
& $Adb wait-for-device

$remote = "/sdcard/Download/焦点触控笔助手"
Write-Host "从平板“下载/焦点触控笔助手”拉取记录..."
& $Adb pull $remote $Destination
if ($LASTEXITCODE -ne 0) {
    Write-Host "公共下载目录不可用，尝试从调试版应用专属目录拉取..."
    $fallback = Join-Path $Destination "app_private"
    New-Item -ItemType Directory -Force -Path $fallback | Out-Null
    & $Adb exec-out run-as com.dsh.styluslogger sh -c "cd files/sessions 2>/dev/null && tar -cf - ." |
        Set-Content -AsByteStream -Path (Join-Path $fallback "sessions.tar")
    if ((Get-Item (Join-Path $fallback "sessions.tar")).Length -gt 512) {
        & tar -xf (Join-Path $fallback "sessions.tar") -C $fallback
        Write-Host "已解包到：$fallback"
    } else {
        throw "没有拉到记录。请确认已在应用里点过“停止并保存”。"
    }
}

Write-Host "记录文件在：$Destination"
