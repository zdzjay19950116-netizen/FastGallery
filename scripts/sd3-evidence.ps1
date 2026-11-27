# SD3 专项取证（docs/plan/极速图库-SD卡性能优化计划书.md §4.3 验收口径）
#
# 只采集"查表路径"的三项指标 —— 首扫/掉帧数字依赖卡的文件级 IO 健康度，
# 卡处于退化态（≈21ms/次 read）时不可信，见 docs/reports/SD4-交接.md §5.1。
#
# 用法： .\scripts\sd3-evidence.ps1 -Runs 2 -OutDir F:\AndroidDev\logs\sd3
#
# 场景：
#   idx    冷启动后首次进 1 万张目录：grid.cardIndex scanned=true/false + grid.firstPage
#   idx2   同进程内二次进同一目录：应 scanned=false（纯查表，1 条 SQL 出页）
#   all    全部照片首屏：grid.firstPage allPhotos=true，全程无 scan.* 重扫
#   fast   10 分钟快速窗口内的二次冷启动：scan.total ... reused=true
#
# 与 sd1-baseline.ps1 的区别：每次点击后都校验"真的进了网格"（本 ROM 上
# 从网格按 BACK 会把整个任务退回桌面、单纯 tap 也可能落在卡片间隙），
# 不校验就会在文件夹页空等 240s。

param(
    [int]$Runs = 2,
    [string]$OutDir = "F:\AndroidDev\logs\sd3",
    [string]$Volume = "8348-141F",
    [string]$BigFolder = "BIG10K"
)

$ErrorActionPreference = "Stop"
$adb = 'F:\AndroidDev\sdk\platform-tools\adb.exe'
$pkg = 'com.fastgallery.local'
$foldersAct = "$pkg/.ui.folders.FoldersActivity"

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir | Out-Null }

function Adb([string[]]$Arguments) { & $adb @Arguments }
function Mark() { @((& $adb logcat -d -v time 2>$null) | Select-String -Pattern 'FastGalleryPerf' | ForEach-Object { $_.Line }) }
# 取打点行并按正则过滤（注意两处坑：
#   ① "$log += Mark | Select-String ..." 会把 Mark 的全部行先塞进 $log、过滤结果丢掉；
#   ② Mark 若用 -join 拼成一个大字符串，Select-String 会把整块日志当成一行返回。
function MarkWhere([string]$Pattern) {
    return @((& $adb logcat -d -v time 2>$null) | Select-String -Pattern 'FastGalleryPerf' |
        Where-Object { $_.Line -match $Pattern } | ForEach-Object { $_.Line })
}
function Top() { ((& $adb shell dumpsys activity activities 2>$null) -join "`n") }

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

function ClearLog {
    for ($i = 0; $i -lt 5; $i++) {
        Adb @('logcat', '-c') | Out-Null
        Start-Sleep -Milliseconds 300
        if ((Mark).Count -eq 0) { return }
    }
}

# 点文本中心；点完校验真的进了网格，没进就重新 dump 再点（最多 3 次）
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

function RunIdx([int]$n) {
    Write-Host "idx run $n：冷启动后首次进 1 万张目录（应查表、不扫目录）"
    ColdStart
    # 等启动那轮卡刷新落定，别和"进目录"抢 IO
    $deadline = (Get-Date).AddSeconds(300)
    while ((Get-Date) -lt $deadline) {
        if ((Mark) -match "scan.total volume=$Volume") { break }
        Start-Sleep -Seconds 2
    }
    EnsureFolders | Out-Null
    $log = @()
    $log += "== boot =="
    $log += MarkWhere "scan.fast|scan.total volume=$Volume"
    if (-not (TapInto $BigFolder)) { $log += "!! 进目录失败"; return $log }
    Start-Sleep -Seconds 3
    $log += "== first enter =="
    $log += MarkWhere "grid.firstPage|grid.cardIndex"
    $log += "== second enter (same process) =="
    Adb @('shell', 'input', 'keyevent', 'BACK') | Out-Null
    Start-Sleep -Milliseconds 800
    EnsureFolders | Out-Null
    if (TapInto $BigFolder) { Start-Sleep -Seconds 3 }
    $log += MarkWhere "grid.firstPage|grid.cardIndex"
    return $log
}

function RunAll([int]$n) {
    Write-Host "all run $n：全部照片首屏（应只查表、不触发全卡扫）"
    ColdStart
    $deadline = (Get-Date).AddSeconds(300)
    while ((Get-Date) -lt $deadline) {
        if ((Mark) -match "scan.total volume=$Volume") { break }
        Start-Sleep -Seconds 2
    }
    EnsureFolders | Out-Null
    $log = @()
    $before = (Mark | Select-String "scan.total volume=$Volume").Count
    if (-not (TapInto '全部照片')) { $log += "!! 进全部照片失败"; return $log }
    Start-Sleep -Seconds 4
    $log += "== allPhotos first page =="
    $log += MarkWhere "grid.firstPage|allPhotos"
    $log += "== scan marks after tap (count before=$before) =="
    $log += MarkWhere "scan.(stat|index|gate|walk|total) volume=$Volume"
    return $log
}

function RunFast([int]$n) {
    Write-Host "fast run $n：快速窗口内二次冷启动（应 reused=true）"
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders
    $deadline = (Get-Date).AddSeconds(120)
    while ((Get-Date) -lt $deadline) {
        if ((Mark) -match "scan.total volume=$Volume") { break }
        Start-Sleep -Seconds 2
    }
    Start-Sleep -Seconds 2
    $log = @()
    $log += "== fast-window cold start =="
    $log += MarkWhere "scan.fast|scan.total|folders.publish"
    return $log
}

EnsurePerfTag
Write-Host "device: $(((Adb @('devices')) -join ' ') -replace "`n", ' ')"

foreach ($s in @('idx', 'all', 'fast')) {
    for ($n = 1; $n -le $Runs; $n++) {
        $log = switch ($s) {
            'idx' { RunIdx $n }
            'all' { RunAll $n }
            'fast' { RunFast $n }
        }
        $path = Join-Path $OutDir "$s-run$n.txt"
        ($log | Where-Object { $null -ne $_ -and "$_" -ne '' }) | Out-File -FilePath $path -Encoding utf8
        Write-Host "  saved $path"
        if ($s -eq 'idx') { Adb @('shell', 'input', 'keyevent', 'BACK') | Out-Null }
        Start-Sleep -Seconds 2
    }
}
Write-Host "done. logs in $OutDir"

