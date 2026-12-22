param(
    [string]$Adb = "",
    [string]$Apk = ""
)

$ErrorActionPreference = "Stop"
if (-not $Adb) {
    $Adb = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
}
if (-not $Apk) {
    $Apk = Join-Path (Split-Path $PSScriptRoot -Parent) "dist\StylusLogger.apk"
}
if (-not (Test-Path -LiteralPath $Adb)) {
    throw "找不到 adb：$Adb。请安装 Android platform-tools，或用 -Adb 指定路径。"
}
if (-not (Test-Path -LiteralPath $Apk)) {
    throw "找不到 APK：$Apk"
}

Write-Host "等待平板连接并授权 USB 调试..."
& $Adb wait-for-device
$state = (& $Adb get-state 2>&1 | Select-Object -First 1)
Write-Host "ADB 状态：$state"

# adb on Windows can be picky about native paths containing non-ASCII
# characters. Stage one ASCII-path copy solely for installation.
$staged = Join-Path $env:TEMP "StylusLogger.apk"
Copy-Item -LiteralPath $Apk -Destination $staged -Force
Write-Host "正在安装 StylusLogger..."
& $Adb install -r $staged
if ($LASTEXITCODE -ne 0) {
    throw "安装失败。请确认平板已解锁并允许 USB 安装；也可以把 APK 直接复制到平板手动安装。"
}
Write-Host "启动焦点触控笔助手..."
& $Adb shell input keyevent KEYCODE_WAKEUP | Out-Null
& $Adb shell am force-stop com.dsh.styluslogger | Out-Null
& $Adb shell am start -n com.dsh.styluslogger/.HomeActivity
Write-Host ""
Write-Host "如果平板仍停在锁屏，请先解锁并打开“焦点触控笔助手”。"
Write-Host "首次启动若弹出 root 授权，请点允许；拒绝也不影响应用层记录和 TXT 报告。"
Write-Host "模块一按提示只用电池触发异常，停止保存后点“分享诊断TXT”；模块二调阈值后点“确定并应用”。"
