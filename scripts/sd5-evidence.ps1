# SD5 专项取证（docs/plan/极速图库-SD卡性能优化计划书.md §4.5 验收口径）
#
# 场景（每个场景 1 次进目录、1 段日志）：
#   first   冷启动 → 进 12MP+EXIF 语料目录（L2 里还没有这个目录）：首屏 ms / 解码 ms / 路径占比
#   again   同进程二次进同一目录：应命中 L1/L2（首屏 ms 掉到几十毫秒级）
#   cold2   杀进程后再进：L2 落盘命中（目标 ≤150ms）
#   fmt     9 类格式目录：每格都有图、无 decode failed
#
# 判读口径：
#   thumb.firstOnScreen ms=...             首屏全部格子有图的耗时（phase1 铺满即算）
#   thumb.decode ms=.. px=160 phase=small    phase1 单张
#   thumb.decode ms=.. px=2xx phase=exact    phase2 单张（列宽精解）
#   thumb.decode ... path=system|exif|imageDecoder|bitmapFactory   走的哪条解码路径
#   thumb.path decoded=N detail=...         路径占比累计
#   thumb.l2hit hits=...                    L2 命中累计
#   thumb.stats detail=P3Perf thumbStats...  退出网格时的缓存体积/命中率/占比快照
#
# 用法： .\scripts\sd5-evidence.ps1 -Runs 2

param(
    [int]$Runs = 2,
    [string]$OutDir = "F:\AndroidDev\logs\sd5",
    [string]$Volume = "8348-141F",
    [string]$Folder = "SD5",
    [string]$ColdFolder = "SD5C",
    [string]$FormatFolder = "SD5_FMT",
    [string]$Only = ""
)

$ErrorActionPreference = "Stop"
$adb = 'F:\AndroidDev\sdk\platform-tools\adb.exe'
$pkg = 'com.fastgallery.local'
$foldersAct = "$pkg/.ui.folders.FoldersActivity"

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir | Out-Null }

function Adb([string[]]$Arguments) { & $adb @Arguments }
function Mark() { @((& $adb logcat -d -v time 2>$null) | Select-String -Pattern 'FastGalleryPerf' | ForEach-Object { $_.Line }) }
# 注意两处坑（SD3 交接 §4.3）：
#   ① "$log += Mark | Select-String ..." 会把 Mark 的全部行先塞进 $log、过滤结果丢掉；
#   ② Mark 若用 -join 拼成一个大字符串，Select-String 会把整块日志当成一行返回。
function MarkWhere([string]$Pattern) {
    return @((& $adb logcat -d -v time 2>$null) | Select-String -Pattern 'FastGalleryPerf' |
        Where-Object { $_.Line -match $Pattern } | ForEach-Object { $_.Line })
}
function Top() { ((& $adb shell dumpsys activity activities 2>$null) -join "`n") }

# 文件夹列表有 1500+ 行，而且会记住上次滚到的位置（脚本连点几次后就停在 F14xx 深处）。
# 目标目录（SD5 / SD5C / SD5_FMT）都排在列表前部，所以先**一把拉回顶部**（60 次快速快扫，
# 扫过头会自动停在顶），再向下逐屏找。之前 12 次不够，12 屏还停在中段，所以 fmt 一直找不到。
function ScrollTop {
    for ($i = 0; $i -lt 60; $i++) {
        Adb @('shell', 'input', 'swipe', '1000', '300', '1000', '950', '60') | Out-Null
    }
    Start-Sleep -Milliseconds 800
}

function EnsurePerfTag { Adb @('shell', 'setprop', 'log.tag.FastGalleryPerf', 'INFO') | Out-Null }

# 屏幕会自己睡回去（一睡 screencap 全白、点击全落空），进来先把常亮打开
function EnsureScreenOn {
    Adb @('shell', 'svc', 'power', 'stayon', 'true') | Out-Null
    Adb @('shell', 'settings', 'put', 'system', 'screen_off_timeout', '1800000') | Out-Null
    for ($i = 0; $i -lt 4; $i++) {
        $focus = ((Adb @('shell', 'dumpsys', 'window')) -join "`n")
        if ($focus -match 'mCurrentFocus=.*(com\.fastgallery\.local|launcher|Launcher)') { return }
        Adb @('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP') | Out-Null
        Start-Sleep -Milliseconds 600
        Adb @('shell', 'input', 'keyevent', '82') | Out-Null
        Start-Sleep -Milliseconds 600
        if ($focus -match 'NotificationShade') { Adb @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null }
        Start-Sleep -Seconds 1
    }
}

function StartFolders {
    EnsureScreenOn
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

# 不要试 `am start -n .../.ui.grid.GridActivity --es folder_path ...`：GridActivity 没导出，
# adb shell(uid=2000) 会直接 SecurityException（not exported from uid），只能靠点文件夹列表。
function InGrid { (Top) -match 'topResumedActivity=.*GridActivity' }

# L2 冷：本 ROM 无 root、release 包不能 run-as，/data 下的 cache 删不掉；`pm clear --cache-only`
# 实测会挂住（adb 进程卡死 5 分钟以上）。所以"冷 L2"用另一份**同一批文件、不同路径**的目录
# （DCIM/SD5C）：路径进 ref → 进 L2 键，天然全是 miss，等价于冷缓存。
function ClearThumbCache {
    $out = ((Adb @('shell', 'pm', 'clear', '--cache-only', $pkg)) -join ' ')
    return "pm clear --cache-only -> $($out.Trim())"
}

function ClearLog {
    for ($i = 0; $i -lt 5; $i++) {
        Adb @('logcat', '-c') | Out-Null
        Start-Sleep -Milliseconds 300
        if ((Mark).Count -eq 0) { return }
    }
}

# 点文本中心；点完校验真的进了网格（本 ROM 上单纯 tap 可能落在卡片间隙）
function TapInto([string]$Text) {
    for ($try = 0; $try -lt 3; $try++) {
        $found = $false
        for ($k = 0; $k -lt 22; $k++) {
            if ($k -eq 0) { ScrollTop }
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
                Adb @('shell', 'input', 'tap', "$($hit[0])", "$($hit[1])") | Out-Null
                $found = $true
                break
            }
            Adb @('shell', 'input', 'swipe', '1000', '900', '1000', '380', '300') | Out-Null
            Start-Sleep -Milliseconds 900
        }
        if (-not $found) { return $false }
        Start-Sleep -Seconds 3
        if (InGrid) { return $true }
        EnsureFolders | Out-Null
    }
    return $false
}

function BackToFolders {
    Adb @('shell', 'input', 'keyevent', 'BACK') | Out-Null
    Start-Sleep -Milliseconds 800
    EnsureFolders | Out-Null
}

# 缓存体积 / 命中率 / 路径占比只在 onDestroy 打；退网格后等一会儿再抓
function StatsAfterExit {
    Start-Sleep -Milliseconds 700
    return MarkWhere "thumb\.stats"
}

# 网格里的内存开销（验收 PSS ≤200MB）
function PssLine {
    $lines = @((Adb @('shell', 'dumpsys', 'meminfo', $pkg)) | ForEach-Object { $_.ToString() })
    # dumpsys meminfo 的汇总行形如 " TOTAL PSS: 123456  TOTAL RSS: ..."，表头那行也含 TOTAL 但要跳过
    $total = $lines | Where-Object { $_ -match '^\s*TOTAL\s+(PSS|RSS)' } | Select-Object -First 1
    if (-not $total) { $total = $lines | Where-Object { $_ -match '^\s*TOTAL:\s*\d' } | Select-Object -First 1 }
    if ($total) { return "pss: $($total.Trim())" }
    return "pss: n/a"
}

# 冷启动后等这一轮卡刷新落定，别和"进目录"抢 IO（卡退化态时整盘 walk 要 20s+）
# -ColdL2 时先清 thumbs/thumbs_small，用来量"冷 L2 首屏"（不清就是 L2 命中场景）
function ColdStart {
    Adb @('shell', 'am', 'force-stop', $pkg) | Out-Null
    Start-Sleep -Seconds 2
    ClearLog
    StartFolders | Out-Null
    $deadline = (Get-Date).AddSeconds(180)
    while ((Get-Date) -lt $deadline) {
        if ((Mark) -match "scan.total volume=$Volume") { break }
        Start-Sleep -Seconds 2
    }
    EnsureFolders | Out-Null
}

# 解码耗时分位数：只统计新解码（L2 命中不算），按 phase 分开，phase 之间不可混着算。
# ms 是含排队/等牌的总耗时；decodeMs 才是解码本身 —— "平均解码 <25ms"看后者。
function DecodeStats([string]$Phase) {
    $lines = MarkWhere "thumb\.decode .*phase=$Phase"
    $totals = @()
    $decodes = @()
    $paths = @{}
    foreach ($line in $lines) {
        $m = [regex]::Match($line, 'ms=(\d+)')
        if ($m.Success) { $totals += [int]$m.Groups[1].Value }
        $d = [regex]::Match($line, 'decodeMs=(\d+)')
        if ($d.Success) { $decodes += [int]$d.Groups[1].Value }
        $p = [regex]::Match($line, 'path=(\w+)')
        if ($p.Success) {
            $key = $p.Groups[1].Value
            $paths[$key] = ([int]$paths[$key]) + 1
        }
    }
    if ($totals.Count -eq 0) { return "n=0" }
    $sorted = $decodes | Sort-Object
    $avg = [int](($decodes | Measure-Object -Average).Average)
    $median = $sorted[[int]($sorted.Count / 2)]
    $p90 = $sorted[[int]([Math]::Floor($sorted.Count * 0.9))]
    $totalAvg = [int](($totals | Measure-Object -Average).Average)
    $pathText = ($paths.GetEnumerator() | ForEach-Object { "$($_.Key):$($_.Value)" }) -join '/'
    return "n=$($totals.Count) totalAvg=${totalAvg}ms decodeAvg=${avg}ms decodeMedian=${median}ms decodeP90=${p90}ms paths=$pathText"
}

function Scenario([string]$name, [int]$n, [scriptblock]$body) {
    if ($Only -and $name -ne $Only) { return }
    Write-Host "$name run $n"
    $log = @()
    $log += "== $name run $n =="
    $log += @(& $body)
    $path = Join-Path $OutDir "$name-run$n.txt"
    ($log | Where-Object { $null -ne $_ -and "$_" -ne '' }) | Out-File -FilePath $path -Encoding utf8
    Write-Host "  saved $path"
}

function EnterFolder([string]$Text, [string]$Label) {
    if (-not (TapInto $Text)) { return @("!! 进 $Text 失败") }
    Start-Sleep -Seconds 2
    $out = @("== $Label ==")
    $out += MarkWhere "grid.firstPage|grid.cardIndex"
    $out += MarkWhere "thumb\.(firstOnScreen|decode|path|l2hit|peak|pin|stats)"
    return $out
}

EnsurePerfTag
Write-Host "device: $(((Adb @('devices')) -join ' ') -replace "`n", ' ')"

foreach ($n in 1..$Runs) {
    Scenario 'first' $n {
        $out = @()
        $out += (ColdStart)
        ClearLog
        # 冷 L2 用另一份同内容、不同路径的目录（SD5C），它的键从没被写过
        $out += EnterFolder $ColdFolder 'first enter (L2 cold)'
        $out += "small: $(DecodeStats 'small')"
        $out += "exact: $(DecodeStats 'exact')"
        $out += PssLine
        BackToFolders
        $out += StatsAfterExit
        # 同进程再进：L1 应该直接命中，decode 条数应为 0
        ClearLog
        $out += EnterFolder $Folder 'second enter (same process, expect L1 hit)'
        $out += "small: $(DecodeStats 'small')"
        $out += "exact: $(DecodeStats 'exact')"
        $out += MarkWhere "thumb\.(memhit|l2hit)"
        BackToFolders
        $out += StatsAfterExit
        $out
    }

    Scenario 'cold2' $n {
        $out = @()
        $out += (ColdStart)
        ClearLog
        $out += EnterFolder $Folder 'cold re-enter (expect L2 hit)'
        $out += "small: $(DecodeStats 'small')"
        $out += "exact: $(DecodeStats 'exact')"
        $out += MarkWhere "thumb\.(memhit|l2hit)"
        $out += PssLine
        BackToFolders
        $out += StatsAfterExit
        $out
    }

    Scenario 'fmt' $n {
        $out = @()
        $out += (ColdStart)
        ClearLog
        # SD5_FMT 在文件夹列表里看不见（只有 avif/heic/gif 这类），所以 9 类格式样本已经并进
        # SD5（60 jpg + 11 格式 = 71 项）：进 SD5 后往下翻到尾部，就是格式那几格。
        if (TapInto $Folder) {
            Start-Sleep -Seconds 3
            $out += "== 9 类格式（SD5 尾部）=="
            for ($i = 0; $i -lt 10; $i++) {
                Adb @('shell', 'input', 'swipe', '1000', '950', '1000', '300', '400') | Out-Null
                Start-Sleep -Milliseconds 700
            }
            Start-Sleep -Seconds 2
            $out += MarkWhere "grid.firstPage"
            $out += MarkWhere "thumb\.path"
            $out += MarkWhere "thumb\.fail"
            $out += PssLine
            $out += "decoded cells=$((MarkWhere 'thumb\.decode').Count) fail=$((MarkWhere 'thumb\.fail').Count)"
            $shot = Join-Path $OutDir "fmt-run$n.png"
            & $adb shell screencap -p /sdcard/sd5fmt.png | Out-Null
            & $adb pull /sdcard/sd5fmt.png $shot | Out-Null
            $out += "screenshot=$shot"
        } else {
            $out += "!! 进 $Folder 失败"
        }
        $out
    }

    # 30 屏连翻：验 tag 校验还生效（不该出现"上一条请求回来盖住新格"的错位图）
    Scenario 'scroll' $n {
        $out = @()
        $out += (ColdStart)
        ClearLog
        if (TapInto 'BIG10K') {
            Start-Sleep -Seconds 2
            for ($i = 0; $i -lt 30; $i++) {
                Adb @('shell', 'input', 'swipe', '1000', '950', '1000', '300', '120') | Out-Null
            }
            Start-Sleep -Seconds 2
            $out += "== BIG10K 连翻 30 屏 =="
            $out += MarkWhere "grid.firstPage"
            $out += "decoded=$((MarkWhere 'thumb\.decode').Count) l2hit=$((MarkWhere 'thumb\.l2hit').Count)"
            $shot = Join-Path $OutDir "scroll-run$n.png"
            & $adb shell screencap -p /sdcard/sd5scroll.png | Out-Null
            & $adb pull /sdcard/sd5scroll.png $shot | Out-Null
            $out += "screenshot=$shot"
        } else {
            $out += "!! 进 BIG10K 失败"
        }
        $out
    }

    Start-Sleep -Seconds 2
}

Write-Host "done. logs in $OutDir"
