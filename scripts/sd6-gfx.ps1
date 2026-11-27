# SD6：文件夹页封面滚动 A/B（同手势、不预热）
#
# 手势：屏宽中心，y 从 0.82H 拖到 0.22H（H = **当前旋转后**的屏高），时长 220ms、间隔 350ms、共 40 次。
#
# 与 SD1 基线 s5 的差别（必须记下来，否则数字没法比）：
# 1. SD1 脚本用的是 `wm size` 的自然竖屏尺寸（1200×2000），在横屏下 y=1640 越界、手势被整段丢弃
#    （本轮实测：0 帧）。这里改成按当前旋转后的尺寸算，sd6 / sd5base 两边用的是**同一个**手势。
# 2. 不再抄 sd1 那段 150s 静置（那是为了躲首扫期间的"主线程假死"，SD4 之后不需要）。
param(
    [string]$Label = "sd6",
    [int]$Runs = 1,
    [string]$OutDir = "F:\AndroidDev\logs\sd6",
    [int]$SettleSec = 30,
    [int]$Swipes = 40
)

$ErrorActionPreference = "Stop"
$adb = 'F:\AndroidDev\sdk\platform-tools\adb.exe'
$pkg = 'com.fastgallery.local'
$act = "$pkg/.ui.folders.FoldersActivity"

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir | Out-Null }

function Adb([string[]]$a) { & $adb @a 2>&1 }
function Shot([string]$path) { cmd /c "`"$adb`" exec-out screencap -p > `"$path`"" }

$raw = (Adb @('shell', 'wm', 'size')) -join ' '
$m = [regex]::Match($raw, '(\d+)x(\d+)')
$w = [int]$m.Groups[1].Value
$h = [int]$m.Groups[2].Value
$rot = (Adb @('shell', 'dumpsys', 'window')) -join "`n"
if ($rot -match 'mCurrentRotation=ROTATION_90' -or $rot -match 'mCurrentRotation=ROTATION_270') {
    $t = $w; $w = $h; $h = $t
}
$x = [int]($w / 2)
$fromY = [int]($h * 0.82)
$toY = [int]($h * 0.22)
Write-Host "  手势基准：${w}x${h}，x=$x，y $fromY -> $toY，${Swipes} 次"

for ($n = 1; $n -le $Runs; $n++) {
    $run = "$Label`-run$n"
    Write-Host "$run：冷启动 → 静置 ${SettleSec}s → 同手势滑动（不预热）"

    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    Adb @('logcat', '-c') | Out-Null
    Adb @('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP') | Out-Null
    Adb @('shell', 'am', 'start', '-W', '-n', $act) | Out-Null

    Start-Sleep -Seconds $SettleSec
    Shot "$OutDir\$run-before.png"
    Adb @('shell', 'dumpsys', 'gfxinfo', $pkg, 'reset') | Out-Null

    for ($i = 0; $i -lt $Swipes; $i++) {
        Adb @('shell', 'input', 'swipe', "$x", "$fromY", "$x", "$toY", '220') | Out-Null
        Start-Sleep -Milliseconds 350
    }
    Start-Sleep -Seconds 4
    Shot "$OutDir\$run-after.png"
    Adb @('shell', 'dumpsys', 'gfxinfo', $pkg) | Out-File "$OutDir\$run-gfx.txt" -Encoding utf8
    (& $adb logcat -d -v time | Select-String 'FastGalleryPerf') | Out-File "$OutDir\$run-perf.txt" -Encoding utf8

    $g = Get-Content "$OutDir\$run-gfx.txt"
    $frames = ($g | Select-String 'Total frames rendered').Line -replace '.*rendered: ', ''
    $g | Select-String 'Total frames rendered|Janky frames:|50th percentile|95th percentile|99th percentile|Number Missed Vsync|Slow UI thread|Slow issue draw' |
        ForEach-Object { "  " + $_.Line.Trim() }
    if ([int]$frames -le 0) { Write-Host "  !! 本次滑动没渲染任何帧（手势被丢弃），样本无效" }
    Write-Host ""
}
