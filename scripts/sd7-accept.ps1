# SD7 真机验收采集（docs/plan/极速图库-SD卡性能优化计划书.md §2 T1–T8 + §4.7 第 3 条）
#
# 一条脚本跑完 SD1–SD6 分散在各处的采集动作，口径全部沿用之前几轮的：
#   first   T1 首次全卡扫描（pm clear → 重建索引；记录 scan.total / 首个 folders.publish / folders.firstScreen）
#   cold    T2 二次冷启动（10 分钟快速窗口内；scan.fast + scan.total + folders.firstScreen）
#   incr    T3 增量 100 张（造 100 个新文件 → 冷启动；scan.total / sniffed / reused）
#   idx     T4+T5 进 1 万张目录（首次 + 同进程二次；grid.firstPage / thumb.firstOnScreen / thumb.decode / thumb.path）
#   all     T8 全部照片首屏（grid.firstPage allPhotos=true）
#   scroll  T6 1500 目录同手势滚动（40 次 220ms，坐标按**旋转后**屏尺寸算）+ gfxinfo + cover.firstCard
#   mem     T7 PSS（文件夹页静置 / 网格翻屏后各一次）
#
# 用法：
#   .\scripts\sd7-accept.ps1 -Runs 3 -OutDir F:\AndroidDev\logs\sd7
#   .\scripts\sd7-accept.ps1 -Scenarios scroll,mem -Runs 2
#
# 注意（都是前面几轮踩过的）：
#   * `setprop log.tag.FastGalleryPerf INFO` 是**进程级**，改完必须 force-stop 重开；
#   * `pm clear --cache-only` 会卡死 adb，只用不带参数的 `pm clear`；清完必须补 appops + 两条 READ_MEDIA_*；
#   * BACK 在这台机上有时不 finish，回文件夹页统一用 `am start`（EnsureFolders）；
#   * 每次点击后校验 topResumedActivity，别在文件夹页空等。
param(
    [string]$Scenarios = "first,cold,incr,idx,all,scroll,mem",
    [int]$Runs = 1,
    [string]$OutDir = "F:\AndroidDev\logs\sd7",
    [string]$Volume = "8348-141F",
    [string]$BigFolder = "BIG10K",
    [string]$IncFolder = "F0001",
    [int]$IncFiles = 100,
    [int]$Swipes = 40
)

$ErrorActionPreference = "Stop"
$adb = 'F:\AndroidDev\sdk\platform-tools\adb.exe'
$pkg = 'com.fastgallery.local'
$foldersAct = "$pkg/.ui.folders.FoldersActivity"
$cardRoot = "/storage/$Volume/DCIM/FGSD"

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir | Out-Null }

function Adb([string[]]$Arguments) { & $adb @Arguments }
function Mark() { @((& $adb logcat -d -v time 2>$null) | Select-String -Pattern 'FastGalleryPerf' | ForEach-Object { $_.Line }) }
# 见 sd3-evidence.ps1 的注释：必须逐行过滤，不能用 "$log += Mark | Select-String"
function MarkWhere([string]$Pattern) {
    return @((& $adb logcat -d -v time 2>$null) | Select-String -Pattern 'FastGalleryPerf' |
        Where-Object { $_.Line -match $Pattern } | ForEach-Object { $_.Line })
}
function Top() { ((& $adb shell dumpsys activity activities 2>$null) -join "`n") }
function ClearLog {
    for ($i = 0; $i -lt 5; $i++) {
        Adb @('logcat', '-c') | Out-Null
        Start-Sleep -Milliseconds 300
        if ((Mark).Count -eq 0) { return }
    }
}
function EnsurePerfTag { Adb @('shell', 'setprop', 'log.tag.FastGalleryPerf', 'INFO') | Out-Null }

function StartFolders {
    Adb @('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP') | Out-Null
    Adb @('shell', 'am', 'start', '-W', '-n', $foldersAct) | Out-Null
}
function EnsureFolders {
    for ($i = 0; $i -lt 8; $i++) {
        if ((Top) -match 'topResumedActivity=.*FoldersActivity') { return $true }
        StartFolders
        Start-Sleep -Seconds 3
    }
    return $false
}
function InGrid { (Top) -match 'topResumedActivity=.*GridActivity' }

function GrantPerms {
    Adb @('shell', 'appops', 'set', $pkg, 'MANAGE_EXTERNAL_STORAGE', 'allow') | Out-Null
    Adb @('shell', 'pm', 'grant', $pkg, 'android.permission.READ_MEDIA_IMAGES') | Out-Null
    Adb @('shell', 'pm', 'grant', $pkg, 'android.permission.READ_MEDIA_VIDEO') | Out-Null
    Adb @('shell', 'setprop', 'log.tag.FastGalleryPerf', 'INFO') | Out-Null
}

function WaitForScan([int]$TimeoutSec = 300) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if ((Mark) -match "scan.total volume=$Volume") { return $true }
        Start-Sleep -Seconds 2
    }
    return $false
}

# 点文本中心；点完校验真的进了网格（本 ROM 上单纯 tap 可能落在卡片间隙）
function TapInto([string]$Text) {
    for ($try = 0; $try -lt 3; $try++) {
        $found = $false
        for ($k = 0; $k -lt 12; $k++) {
            Adb @('shell', 'uiautomator', 'dump', '/sdcard/ui.xml') | Out-Null
            $xml = ((& $adb shell cat /sdcard/ui.xml) -join '')
            $hit = $null
            foreach ($m in [regex]::Matches($xml, 'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')) {
                if ($m.Groups[1].Value -eq $Text) {
                    $hit = @(
                        [int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2),
                        [int](([int]$m.Groups[3].Value + [int]$m.Groups[5].Value) / 2)
                    )
                }
            }
            if ($null -ne $hit) {
                Write-Host "  tap '$Text' at $($hit[0]),$($hit[1]) (try $($try + 1))"
                Adb @('shell', 'input', 'tap', "$($hit[0])", "$($hit[1])") | Out-Null
                $found = $true
                break
            }
            Adb @('shell', 'input', 'swipe', '1000', '900', '1000', '380', '300') | Out-Null
            Start-Sleep -Milliseconds 900
        }
        if (-not $found) { Write-Host "  !! 找不到 '$Text'"; return $false }
        Start-Sleep -Seconds 3
        if (InGrid) { return $true }
        Write-Host "  !! 点了但没进网格，重试"
        EnsureFolders | Out-Null
    }
    return $false
}

function ColdStart {
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
}

# ---------------------------------------------------------------- 场景

function RunFirst([int]$n) {
    Write-Host "first run $n：pm clear → 首次全卡扫描（T1 ≤20s，3s 内先出部分目录）"
    Adb @('shell', 'pm', 'clear', $pkg) | Out-Null
    Start-Sleep -Seconds 3
    GrantPerms
    ClearLog
    $t0 = Get-Date
    StartFolders
    $log = @()
    $ok = WaitForScan 600
    $scanSec = [int](((Get-Date) - $t0).TotalSeconds)
    if (-not $ok) { $log += "!! 600s 内没等到 scan.total" }
    $log += "== wall clock =="
    $log += "scanWallSec=$scanSec"
    $log += "== scan =="
    $log += MarkWhere "scan.(fast|total|walk|sniff|stat|index|aggregate|persist|gate)"
    $log += "== first publish (3s 内是否先出目录) =="
    $log += MarkWhere "folders.publish|folders.scanProgress|folders.firstScreen"
    $log += "== index size =="
    # 注意：要数**整卷**，不是只数 FGSD 语料目录（scan.total 的 entries 也是整卷口径）
    $log += (@((& $adb shell "find /storage/$Volume -type f 2>/dev/null | wc -l") -join '') | ForEach-Object { "find-whole-volume=$_".Trim() })
    $log += (@((& $adb shell "find $cardRoot -type f 2>/dev/null | wc -l") -join '') | ForEach-Object { "find-corpus=$_".Trim() })
    return $log
}

function RunCold([int]$n) {
    Write-Host "cold run $n：快速窗口内二次冷启动（T2 ≤3s 出目录）"
    ClearLog
    ColdStart
    $log = @()
    $ok = WaitForScan 120
    if (-not $ok) { $log += "!! 120s 内没等到 scan.total" }
    $log += "== fast-window cold start =="
    $log += MarkWhere "scan.fast|scan.total|folders.publish|folders.firstScreen"
    return $log
}

function RunIncr([int]$n) {
    Write-Host "incr run $n：造 $IncFiles 个新文件 → 冷启动（T3 ≤2s）"
    $seed = "$cardRoot/$IncFolder/01.jpg"
    $cmd = "cd $cardRoot/$IncFolder && for i in `$(seq -w 1 $IncFiles); do cp 01.jpg `"inc_`$i.jpg`"; done; echo done"
    Adb @('shell', $cmd) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    ColdStart
    $log = @()
    $ok = WaitForScan 180
    if (-not $ok) { $log += "!! 180s 内没等到 scan.total" }
    $log += "== incremental scan =="
    $log += MarkWhere "scan.(fast|total|walk|sniff|index|aggregate|persist)|index.delete"
    return $log
}

function RunIdx([int]$n) {
    Write-Host "idx run $n：进 1 万张目录（T4 ≤300ms / T5 首屏 ≤1.0s）"
    EnsureFolders | Out-Null
    $log = @()
    if (-not (TapInto $BigFolder)) { $log += "!! 进目录失败"; return $log }
    Start-Sleep -Seconds 3
    $log += "== first enter =="
    $log += MarkWhere "grid.firstPage|grid.cardIndex|thumb.firstOnScreen|thumb.decode|thumb.path|thumb.l2hit"
    $log += "== second enter (same process) =="
    $log += "back"
    EnsureFolders | Out-Null
    if (TapInto $BigFolder) { Start-Sleep -Seconds 3 }
    $log += MarkWhere "grid.firstPage|grid.cardIndex|thumb.firstOnScreen|thumb.l2hit"
    return $log
}

function RunAll([int]$n) {
    Write-Host "all run $n：全部照片首屏（T8 ≤1s）"
    $log = @()
    # 列表会记住上次滚动位置（1500 行，12 屏扫不回来）→ 重启进程让它回顶，否则找不到"全部照片"卡片
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    StartFolders
    Start-Sleep -Seconds 4
    EnsureFolders | Out-Null
    $before = (Mark | Select-String "scan.total volume=$Volume").Count
    $wait = @('全部照片', 'All photos', 'All')
    $entered = $false
    foreach ($w in $wait) { if (TapInto $w) { $entered = $true; break } }
    if (-not $entered) { $log += "!! 进全部照片失败"; return $log }
    Start-Sleep -Seconds 4
    $log += "== allPhotos first page =="
    $log += MarkWhere "grid.firstPage|allPhotos|thumb.firstOnScreen"
    $log += "== scan marks after tap (count before=${before}) =="
    $log += MarkWhere "scan.(stat|index|gate|walk|total) volume=$Volume"
    return $log
}

function RunScroll([int]$n) {
    Write-Host "scroll run $n：同手势 40 次滑动（T6 掉帧 ≤1%）"
    # 按**旋转后**的屏尺寸算坐标（SD1 用自然竖屏值会让手势整段越界被丢弃）
    $raw = ((Adb @('shell', 'wm', 'size')) -join ' ')
    $m = [regex]::Match($raw, '(\d+)x(\d+)')
    $w = [int]$m.Groups[1].Value; $h = [int]$m.Groups[2].Value
    $rot = ((Adb @('shell', 'dumpsys', 'window')) -join "`n")
    if ($rot -match 'mCurrentRotation=ROTATION_90' -or $rot -match 'mCurrentRotation=ROTATION_270') { $t = $w; $w = $h; $h = $t }
    $x = [int]($w / 2); $fromY = [int]($h * 0.82); $toY = [int]($h * 0.22)
    Write-Host "  手势基准：${w}x${h}，x=$x，y $fromY -> $toY，$Swipes 次"

    $log = @()
    ClearLog
    ColdStart
    Start-Sleep -Seconds 30
    Adb @('shell', 'dumpsys', 'gfxinfo', $pkg, 'reset') | Out-Null
    $t0 = Get-Date
    for ($i = 0; $i -lt $Swipes; $i++) {
        Adb @('shell', 'input', 'swipe', "$x", "$fromY", "$x", "$toY", '220') | Out-Null
        Start-Sleep -Milliseconds 350
    }
    Start-Sleep -Seconds 4
    $gfx = ((& $adb shell dumpsys gfxinfo $pkg) -join "`n")
    $log += "== gfxinfo（手势 $Swipes 次 / $([int](((Get-Date)-$t0).TotalSeconds))s） =="
    $log += @($gfx -split "`n" | Where-Object {
        $_ -match 'Total frames rendered|Janky frames:|50th percentile|95th percentile|99th percentile|Number Missed Vsync|Slow UI thread|Slow issue draw commands'
    } | ForEach-Object { $_.Trim() })
    $log += "== cover =="
    $log += MarkWhere "cover.firstCard|cover.compose|cover.requests|cover.paths|cover.stats"
    if ($gfx -match 'Total frames rendered: 0') { $log += "!! 本次滑动没渲染任何帧（手势被丢弃），样本无效" }
    return $log
}

function RunMem([int]$n) {
    Write-Host "mem run $n：PSS（T7 ≤200MB）"
    $log = @()
    # 同 all：重启回顶，否则列表停在 F12xx 附近，TapInto 只往下滑找不到 BIG10K
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    EnsureFolders | Out-Null
    Start-Sleep -Seconds 20
    $log += "== folders idle 20s =="
    $log += @(((& $adb shell dumpsys meminfo $pkg) -join "`n") -split "`n" | Where-Object { $_ -match 'TOTAL PSS|^ *TOTAL ' -or $_ -match 'Native Heap|Dalvik Heap|EGL mtrack' } | ForEach-Object { $_.Trim() })
    if (TapInto $BigFolder) {
        for ($i = 0; $i -lt 10; $i++) {
            Adb @('shell', 'input', 'swipe', '1000', '1100', '1000', '300', '260') | Out-Null
            Start-Sleep -Milliseconds 400
        }
        Start-Sleep -Seconds 3
        $log += "== grid after 10 swipes =="
        $log += @(((& $adb shell dumpsys meminfo $pkg) -join "`n") -split "`n" | Where-Object { $_ -match 'TOTAL PSS|Native Heap|Dalvik Heap|EGL mtrack' } | ForEach-Object { $_.Trim() })
    } else { $log += "!! 进目录失败，网格 PSS 未采" }
    return $log
}

# ---------------------------------------------------------------- 主流程

EnsurePerfTag
Write-Host "device: $(((& $adb devices) -join ' ') -replace "`n", ' ')"
Write-Host "scenarios=$Scenarios runs=$Runs out=$OutDir"

$list = $Scenarios -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ }
foreach ($s in $list) {
    for ($n = 1; $n -le $Runs; $n++) {
        $log = switch ($s) {
            'first' { RunFirst $n }
            'cold' { RunCold $n }
            'incr' { RunIncr $n }
            'idx' { RunIdx $n }
            'all' { RunAll $n }
            'scroll' { RunScroll $n }
            'mem' { RunMem $n }
            default { @("!! 未知场景 $s") }
        }
        $path = Join-Path $OutDir "$s-run$n.txt"
        ($log | Where-Object { $null -ne $_ -and "$_" -ne '' }) | Out-File -FilePath $path -Encoding utf8
        Write-Host "  saved $path"
        if ($s -eq 'idx' -or $s -eq 'all' -or $s -eq 'mem') { EnsureFolders | Out-Null }
        Start-Sleep -Seconds 2
    }
}

# 汇总：把所有打点行拼进 summary.txt，报告按场景取值
$sum = Join-Path $OutDir "summary.txt"
Get-ChildItem $OutDir -Filter "*-run*.txt" |
    Sort-Object Name |
    ForEach-Object { "### $($_.BaseName)"; Get-Content $_.FullName } |
    Out-File -FilePath $sum -Encoding utf8
Write-Host "done. logs in $OutDir（汇总 $sum）"
