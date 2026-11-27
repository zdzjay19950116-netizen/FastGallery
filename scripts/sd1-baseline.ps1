# SD1 基线采集脚本（docs/plan/极速图库-SD卡性能优化计划书.md §4.1 / §6.2）
#
# 干什么：把 8 个场景各跑 N 次，每次把 FastGalleryPerf 打点落到 F:\AndroidDev\logs\sd1\<场景>-run<N>.txt
# 口径：同机同手势、不预热；首扫前 pm clear（并重授权限），其余场景不预热、每次 force-stop。
#
# 用法（先决条件：设备已连、SD 卡 /storage/8348-141F 已挂载、语料已生成）：
#   .\scripts\sd1-baseline.ps1 -Scenario s1 -Runs 3
#   .\scripts\sd1-baseline.ps1 -Scenario all -Runs 3
#
# 场景：
#   s1 首次全卡扫描（清数据 + 冷启动）
#   s2 二次冷启动（索引已建，仍会重扫）
#   s3 冷启动后立刻进 1 万张目录（首次）
#   s4 同一进程内二次进同一个 1 万张目录（60s TTL 内）
#   s5 1500 目录连续滑动（封面请求数 + gfxinfo 掉帧）
#   s6 "全部照片"首屏
#   s7 内置卷增量变更后的防抖刷新（push 一张图触发 ContentObserver）
#   s8 插拔卡后：**无法用 adb 模拟**（MEDIA_UNMOUNTED/MOUNTED 是保护广播），脚本只打印说明
#   s9 SD4 快速窗口：卡 10 分钟内没动 → 第二次冷启动只 stat 目录（验 scan.total ≤5s、fast=true）
#   s10 SD4 增量：新增 100 张后冷启动，只重扫变动目录（验 scan.total ≤2s、fast=false）

param(
    [string]$Scenario = "all",
    [int]$Runs = 3,
    [string]$OutDir = "F:\AndroidDev\logs\sd1",
    [string]$Volume = "8348-141F",
    [string]$BigFolder = "DCIM/FGBIG/BIG10K",
    [int]$BigCount = 10000,
    # s10 用来做增量改动的目录（语料里的普通 20 张目录）
    [string]$IncrFolder = "DCIM/FGSD/F0001"
)

$ErrorActionPreference = "Stop"
$adb = 'F:\AndroidDev\sdk\platform-tools\adb.exe'
$pkg = 'com.fastgallery.local'
$foldersAct = "$pkg/.ui.folders.FoldersActivity"
$gridAct = "$pkg/.ui.grid.GridActivity"

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir | Out-Null }

function Adb([string[]]$Arguments) { & $adb @Arguments }

function EnsurePerfTag {
    Adb @('shell', 'setprop', 'log.tag.FastGalleryPerf', 'INFO')
}

function GrantAll {
    Adb @('shell', 'pm', 'clear', $pkg) | Out-Null
    Adb @('shell', 'pm', 'grant', $pkg, 'android.permission.READ_MEDIA_IMAGES') | Out-Null
    Adb @('shell', 'pm', 'grant', $pkg, 'android.permission.READ_MEDIA_VIDEO') | Out-Null
    Adb @('shell', 'appops', 'set', $pkg, 'MANAGE_EXTERNAL_STORAGE', 'allow') | Out-Null
}

function StartFolders {
    Adb @('shell', 'am', 'start', '-W', '-n', $foldersAct) | Out-Null
}

# 本 ROM（Lenovo TB128FU）上从 GridActivity 按 BACK 会直接把整个任务退回桌面，
# 之后 TapByText 会在桌面上空找卡片、白等一轮。所以每次 BACK 之后都确认文件夹页
# 还在前台，不在就重新拉起来。
function EnsureFolders {
    for ($i = 0; $i -lt 8; $i++) {
        $top = (& $adb shell dumpsys activity activities 2>$null) -join "`n"
        if ($top -match 'topResumedActivity=.*FoldersActivity') { return }
        StartFolders
        Start-Sleep -Seconds 3
    }
    Write-Host "  !! 文件夹页拉不起来"
}

# GridActivity 没有 exported，adb 的 am start 会被判 Permission Denial（uid 2000 不是本 App），
# 所以「进目录」只能像用户一样在文件夹页点卡片。下面两个函数用 uiautomator 找文本中心再点。
function GetTextCenter([string]$Text) {
    Adb @('shell', 'uiautomator', 'dump', '/sdcard/ui.xml') | Out-Null
    $xml = (& $adb shell cat /sdcard/ui.xml) -join ''
    foreach ($m in [regex]::Matches($xml, 'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')) {
        if ($m.Groups[1].Value -eq $Text) {
            $x1 = [int]$m.Groups[2].Value; $y1 = [int]$m.Groups[3].Value
            $x2 = [int]$m.Groups[4].Value; $y2 = [int]$m.Groups[5].Value
            return @([int](($x1 + $x2) / 2), [int](($y1 + $y2) / 2))
        }
    }
    return $null
}

function TapByText([string]$Text, [int]$WaitSec = 20) {
    $deadline = (Get-Date).AddSeconds($WaitSec)
    while ((Get-Date) -lt $deadline) {
        $c = GetTextCenter $Text
        if ($null -ne $c) {
            Adb @('shell', 'input', 'tap', "$($c[0])", "$($c[1])") | Out-Null
            Write-Host "  tap '$Text' at $($c[0]),$($c[1])"
            return $true
        }
        # 卡在屏幕外时（多卷分组会把 SD 分组往下推）——先往上滚一屏再找
        Adb @('shell', 'input', 'swipe', '1000', '900', '1000', '380', '300') | Out-Null
        Start-Sleep -Milliseconds 900
    }
    Write-Host "  !! 找不到 '$Text'"
    return $false
}

function StartGrid([string]$Folder, [string]$Title, [int]$Count, [bool]$AllPhotos = $false) {
    # 只作为兜底保留（正常路径是 TapByText）；从 shell 发会 Permission Denial
    $args = @('shell', 'am', 'start', '-W', '-n', $gridAct,
        '--es', 'volume_id', $Volume, '--es', 'folder_path', $Folder,
        '--es', 'title', $Title, '--ei', 'count', $Count)
    if ($AllPhotos) { $args += @('--ez', 'all_photos', 'true') }
    Adb $args | Out-Null
}

# 清 logcat 并确认真的空了（否则 WaitForLog 会命中上一轮残留的同一行，整段计时全错）
function ClearLog {
    for ($i = 0; $i -lt 5; $i++) {
        Adb @('logcat', '-c') | Out-Null
        Start-Sleep -Milliseconds 400
        $n = ((& $adb logcat -d 2>$null) | Measure-Object).Count
        if ($n -le 2) { return }
    }
    Write-Host "  !! logcat 没清干净，残留 $n 行"
}

function WaitForLog([string]$Pattern, [int]$TimeoutSec = 240) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $hit = (& $adb logcat -d -v time 2>$null) | Select-String -Pattern $Pattern
        if ($hit) { return $true }
        Start-Sleep -Milliseconds 1000
    }
    return $false
}

function SaveLog([string]$Name) {
    $file = Join-Path $OutDir "$Name.txt"
    (& $adb logcat -d -v time 2>$null) | Out-File -FilePath $file -Encoding utf8
    Write-Host "  saved $file"
}

function SaveGfx([string]$Name) {
    $file = Join-Path $OutDir "$Name-gfxinfo.txt"
    (& $adb shell dumpsys gfxinfo $pkg 2>$null) | Out-File -FilePath $file -Encoding utf8
    Write-Host "  saved $file"
}

function ScreenSize {
    $raw = (& $adb shell wm size) -join ' '
    $m = [regex]::Match($raw, '(\d+)x(\d+)')
    if ($m.Success) { return @([int]$m.Groups[1].Value, [int]$m.Groups[2].Value) }
    return @(1200, 2000)
}

function RunS1([int]$n) {
    Write-Host "s1 run $n：清数据 + 冷启动（首次全卡扫描）"
    GrantAll
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Adb @('logcat', '-c') | Out-Null
    StartFolders
    # 等"刷新完成后的那次发布"，而不是第一行 scan.total（内置卷 0 条也会先打一行）
    $ok = WaitForLog 'folders\.publish fromCache=false' 420
    Start-Sleep -Seconds 3
    SaveLog "s1-run$n"
    if (-not $ok) { Write-Host "  !! 420s 内没等到 refresh 完成" }
}

function RunS2([int]$n) {
    Write-Host "s2 run $n：二次冷启动（索引已建）"
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Adb @('logcat', '-c') | Out-Null
    StartFolders
    $ok = WaitForLog 'folders\.publish fromCache=false' 420
    Start-Sleep -Seconds 3
    SaveLog "s2-run$n"
    if (-not $ok) { Write-Host "  !! 420s 内没等到 refresh 完成" }
}

function RunS3([int]$n) {
    Write-Host "s3 run $n：冷启动等首屏刷新落定后，进 1 万张目录（GridRepository 卡扫缓存为空）"
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Adb @('logcat', '-c') | Out-Null
    StartFolders
    # 先等启动那轮全量刷新结束（否则量到的是"两次全卡扫互抢"的极端值，另列为极端场景）
    $warm = WaitForLog 'folders\.publish fromCache=false' 240
    if (-not $warm) { Write-Host "  !! 240s 内启动刷新没完成" }
    TapByText 'BIG10K' 25 | Out-Null
    $ok = WaitForLog 'grid\.firstPage' 240
    Start-Sleep -Seconds 2
    SaveLog "s3-run$n"
    if (-not $ok) { Write-Host "  !! 240s 内没等到 grid.firstPage" }
}

function RunS4([int]$n) {
    Write-Host "s4 run $n：同进程二次进同一目录（SD3 起第二次应直接查 media_index，scanned=false）"
    # 前置：上一轮停在 BIG10K 网格。先返回文件夹页，再点一次同一张卡
    Adb @('shell', 'input', 'keyevent', 'BACK') | Out-Null
    Start-Sleep -Milliseconds 800
    Adb @('logcat', '-c') | Out-Null
    if (-not (TapByText 'BIG10K' 10)) { StartFolders; TapByText 'BIG10K' 20 | Out-Null }
    # SD3：卡卷不再扫盘，命中看 grid.cardIndex scanned=false（不再有 grid.cardScan）
    $ok = WaitForLog 'grid\.cardIndex .*scanned=false' 180
    if ($ok) { WaitForLog 'grid\.firstPage' 30 | Out-Null }
    Start-Sleep -Seconds 2
    SaveLog "s4-run$n"
    if (-not $ok) { Write-Host "  !! 180s 内没等到索引命中（scanned=false）" }
}

# s34：一次冷启动里连量两次同一目录 —— 首次冷（GridRepository 缓存为空，要全卡扫）
# 与 60s TTL 内二次（应命中缓存）。两个场景必须同进程连着跑，否则 TTL 早已过期，
# 量到的还是"冷进目录"。
function RunS34([int]$n) {
    Write-Host "s34 run $n：冷启动后先后两次进 1 万张目录（首次查表 / 索引命中二次）"
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
    # 关键：先等启动那轮 SD 卡刷新落定（scan.total volume=<卡>），别让"卡刷新 + 进目录"互抢
    $started = WaitForLog "scan\.total volume=$Volume" 300
    if (-not $started) { Write-Host "  !! 300s 内启动卡刷新没完成" }
    TapByText 'BIG10K' 25 | Out-Null
    $cold = WaitForLog 'grid\.firstPage' 240
    if (-not $cold) { Write-Host "  !! 240s 内没等到首次 grid.firstPage" }
    Adb @('shell', 'input', 'keyevent', 'BACK') | Out-Null
    Start-Sleep -Milliseconds 700
    EnsureFolders
    TapByText 'BIG10K' 8 | Out-Null
    # SD3：第二次进目录应当 scanned=false（目录已在索引里，一条 SQL 出页）
    $hit = WaitForLog 'grid\.cardIndex .*scanned=false' 120
    if (-not $hit) { Write-Host "  !! 120s 内没有索引命中（scanned=false）" }
    Start-Sleep -Seconds 2
    SaveLog "s34-run$n"
}

# 主线程被首扫后续工作占住时，InputDispatcher 会直接丢弃手势（日志里能看到
# "not sending touch gesture ... because it is not responsive"），此时滑出来的
# 样本全是空跑。这里用"发一个手势后帧数有没有增加"做探针，确认真的能滚动再计时。
function GetFrameCount {
    $raw = (& $adb shell dumpsys gfxinfo $pkg 2>$null) -join "`n"
    $m = [regex]::Match($raw, 'Total frames rendered:\s*(\d+)')
    if ($m.Success) { return [int]$m.Groups[1].Value }
    return -1
}

function WaitUntilScrollable([int]$TimeoutSec = 180) {
    $size = ScreenSize
    $x = [int]($size[0] / 2)
    $fromY = [int]($size[1] * 0.82)
    $toY = [int]($size[1] * 0.22)
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $before = GetFrameCount
        Adb @('shell', 'input', 'swipe', "$x", "$fromY", "$x", "$toY", '300') | Out-Null
        Start-Sleep -Milliseconds 1200
        $after = GetFrameCount
        if ($after -gt $before -and $before -ge 0) { return $true }
    }
    return $false
}

# "能不能滑动"用 InputDispatcher 的直接信号判定：发一个手势，若多出一条
# "not responsive" 就说明主线程还没空出手来（此时滑出来的样本全是丢帧空跑）。
function WaitUntilInputOk([int]$TimeoutSec = 240) {
    $size = ScreenSize
    $x = [int]($size[0] / 2)
    $fromY = [int]($size[1] * 0.82)
    $toY = [int]($size[1] * 0.22)
    $t0 = Get-Date
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $before = ((& $adb logcat -d 2>$null) | Select-String 'not responsive' | Measure-Object).Count
        Adb @('shell', 'input', 'swipe', "$x", "$fromY", "$x", "$toY", '300') | Out-Null
        Start-Sleep -Milliseconds 1500
        $after = ((& $adb logcat -d 2>$null) | Select-String 'not responsive' | Measure-Object).Count
        if ($after -le $before) {
            Write-Host "  主线程在第 $([int]((Get-Date) - $t0).TotalSeconds) 秒开始接受手势"
            return $true
        }
    }
    return $false
}

# 首屏画出来 ≠ 能滑动：1500+ 封面排队解码时，画面已经完整，但手势会被整段丢弃
# （实测量到过"40 次滑动渲染 0 帧"）。所以滑之前要连续两次确认"一次滑动真的换来一屏帧"。
function EnsureScrollable([int]$TimeoutSec = 240) {
    $size = ScreenSize
    $x = [int]($size[0] / 2)
    $fromY = [int]($size[1] * 0.82)
    $toY = [int]($size[1] * 0.22)
    $t0 = Get-Date
    $streak = 0
    while (((Get-Date) - $t0).TotalSeconds -lt $TimeoutSec) {
        $b = GetFrameCount
        Adb @('shell', 'input', 'swipe', "$x", "$fromY", "$x", "$toY", '300') | Out-Null
        Start-Sleep -Milliseconds 1500
        $a = GetFrameCount
        if ($b -ge 0 -and $a - $b -ge 20) {
            $streak++
            if ($streak -ge 2) {
                Write-Host "  第 $([int]((Get-Date) - $t0).TotalSeconds) 秒确认可滑动（连续两次各多出 ≥20 帧）"
                return $true
            }
        } else {
            $streak = 0
        }
    }
    return $false
}

function RunS5([int]$n) {
    Write-Host "s5 run $n：1500 目录连续滑动（同手势，不预热）"
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
    $ready = WaitForLog "folders\.publish fromCache=false" 240
    if (-not $ready) { Write-Host "  !! 240s 内首扫没落定" }
    # 首屏画出来 ≠ 能滑动：1500+ 封面排队解码期间手势会被整段丢弃。这里不再反复 dump
    # logcat（几 MB 的 dump 本身会把 adbd/设备压住，反而更滑不动），固定静置后直接滑，
    # 滑完用"渲染帧数 > 0"验样本有效性。
    $size = ScreenSize
    $x = [int]($size[0] / 2)
    $fromY = [int]($size[1] * 0.82)
    $toY = [int]($size[1] * 0.22)
    $okFrames = 0
    foreach ($settle in @(150, 60)) {
        Start-Sleep -Seconds $settle
        Adb @('shell', 'dumpsys', 'gfxinfo', $pkg, 'reset') | Out-Null
        for ($i = 0; $i -lt 40; $i++) {
            Adb @('shell', 'input', 'swipe', "$x", "$fromY", "$x", "$toY", '220') | Out-Null
            Start-Sleep -Milliseconds 350      # 给手势投递与一帧渲染留时间，避免手势被合并/丢弃
        }
        Start-Sleep -Seconds 4
        $okFrames = GetFrameCount
        if ($okFrames -gt 0) { break }
        Write-Host "  !! 静置 ${settle}s 后仍滑不动（渲染 0 帧），再等一轮"
    }
    SaveGfx "s5-run$n"
    SaveLog "s5-run$n"
    if ($okFrames -le 0) { Write-Host "  !! 本次滑动没渲染任何帧（手势被丢弃），样本无效" }
    else { Write-Host "  滑动渲染帧数 $okFrames" }
}

function RunS6([int]$n) {
    Write-Host "s6 run $n：全部照片首屏"
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
    $ready = WaitForLog "folders\.publish fromCache=false" 240
    if (-not $ready) { Write-Host "  !! 240s 内首扫没落定" }
    TapByText '全部照片' 25 | Out-Null
    $ok = WaitForLog 'grid\.firstPage' 240
    Start-Sleep -Seconds 2
    SaveLog "s6-run$n"
    if (-not $ok) { Write-Host "  !! 240s 内没等到 grid.firstPage" }
}

function RunS7([int]$n) {
    Write-Host "s7 run $n：内置卷增量变更后的防抖刷新"
    StartFolders
    WaitForLog "folders\.publish fromCache=false" 240 | Out-Null
    Start-Sleep -Seconds 2
    $stamp = Get-Date -Format 'HHmmss'
    Adb @('shell', 'mkdir', '-p', '/sdcard/DCIM/Camera') | Out-Null
    ClearLog
    Adb @('push', 'F:\AndroidDev\testdata\base.jpg', "/sdcard/DCIM/Camera/sd1_$stamp.jpg") | Out-Null
    # push 完成后 ContentObserver 300ms 防抖 → refreshVolumeInternal(内置卷) → scan.total
    $ok = WaitForLog 'scan\.total volume=primary' 90
    Start-Sleep -Seconds 2
    SaveLog "s7-run$n"
    Adb @('shell', 'rm', "-f", "/sdcard/DCIM/Camera/sd1_$stamp.jpg") | Out-Null
    if (-not $ok) { Write-Host "  !! 90s 内没等到 scan.total" }
}

# s9：SD4 快速窗口（同一张卡 10 分钟内没动过）—— 冷启动只 stat 目录，不走 readdir
#     口径：先跑一次把索引写全，紧接着再冷启动一次，看 `scan.total ... fast=true` 的 ms（目标 ≤5s）
function RunS9([int]$n) {
    Write-Host "s9 run $n：快速窗口内的二次冷启动（验 scan.total ≤5s 且 fast=true）"
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
    $first = WaitForLog "scan\.total volume=$Volume" 300
    Start-Sleep -Seconds 3
    # 第二段：lastScanAt 刚写、卡没动，必须命中快速窗口
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
    $fast = WaitForLog "scan\.total volume=$Volume.*fast=true" 120
    Start-Sleep -Seconds 2
    SaveLog "s9-run$n"
    if (-not $first) { Write-Host "  !! 第一段 300s 内没等到 scan.total" }
    if (-not $fast) { Write-Host "  !! 没等到 fast=true（窗口过期 / 指纹不命中），看 s9-run$n.txt" }
}

# s10：SD4 增量 —— 往 DCIM/Camera 新增 100 张后立刻冷启动。
#      verifyFast 会报出"只有这个目录变了"，扫描只重扫它（其余子树从索引铺回来），
#      所以 `scan.total` 应该是 fast=false 但毫秒数很小（目标 ≤2s）。
function RunS10([int]$n) {
    Write-Host "s10 run $n：新增 100 张后的增量扫描（验 scan.total ≤2s、fast=false）"
    $dir = "/storage/$Volume/$IncrFolder"
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
    WaitForLog "scan\.total volume=$Volume" 300 | Out-Null
    Start-Sleep -Seconds 3

    $stamp = Get-Date -Format 'HHmmss'
    # 先推一张已知的图当种子，再在设备侧 cp 出 100 个（比 adb push 100 次快一个数量级）
    Adb @('push', 'F:\AndroidDev\testdata\base.jpg', "$dir/sd4seed.jpg") | Out-Null
    Adb @('shell', "cd $dir && for i in `$(seq -w 1 100); do cp sd4seed.jpg inc_${stamp}_`$i.jpg; done") | Out-Null

    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
    $ok = WaitForLog "scan\.total volume=$Volume.*fast=false" 300
    Start-Sleep -Seconds 2
    SaveLog "s10-run$n"
    Adb @('shell', "rm -f $dir/inc_${stamp}_* $dir/sd4seed.jpg") | Out-Null
    if (-not $ok) { Write-Host "  !! 没等到 fast=false 的 scan.total，看 s10-run$n.txt" }
}

EnsurePerfTag
Write-Host "device: $((& $adb devices | Select-Object -Skip 1) -join ' ')"

$list = if ($Scenario -eq 'all') { @('s1', 's2', 's34', 's5', 's6', 's7', 's8', 's9', 's10') } else { $Scenario.Split(',') }
foreach ($s in $list) {
    switch ($s) {
        's1' { 1..$Runs | ForEach-Object { RunS1 $_ } }
        's2' { 1..$Runs | ForEach-Object { RunS2 $_ } }
        's3' { 1..$Runs | ForEach-Object { RunS3 $_ } }
        's4' { 1..$Runs | ForEach-Object { RunS4 $_ } }
        's34' { 1..$Runs | ForEach-Object { RunS34 $_ } }
        's5' { 1..$Runs | ForEach-Object { RunS5 $_ } }
        's6' { 1..$Runs | ForEach-Object { RunS6 $_ } }
        's7' { 1..$Runs | ForEach-Object { RunS7 $_ } }
        's8' { Write-Host "s8 跳过：插拔卡广播受系统保护，adb 无法模拟；见 docs/reports/SD1-基线.md 的未测说明" }
        's9' { 1..$Runs | ForEach-Object { RunS9 $_ } }
        's10' { 1..$Runs | ForEach-Object { RunS10 $_ } }
        default { Write-Host "未知场景 $s" }
    }
}
Write-Host "done. logs in $OutDir"
