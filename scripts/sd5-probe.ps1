# SD5 打点小探针：拉回列表顶部 → 下滚一屏 → 点 SD5 → 打印 perf 关键行
param([string]$Target = "SD5", [int]$SeedScrolls = 1)

$adb = 'F:\AndroidDev\sdk\platform-tools\adb.exe'

function Txt {
    & $adb shell uiautomator dump /sdcard/ui.xml | Out-Null
    return ((& $adb shell cat /sdcard/ui.xml) -join '')
}

function Hit([string]$xml, [string]$text) {
    foreach ($m in [regex]::Matches($xml, 'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')) {
        if ($m.Groups[1].Value -eq $text) {
            $x = [int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)
            $y = [int](([int]$m.Groups[3].Value + [int]$m.Groups[5].Value) / 2)
            return @($x, $y)
        }
    }
    return $null
}

& $adb logcat -c
& $adb shell am force-stop com.fastgallery.local | Out-Null
Start-Sleep -Seconds 2
& $adb shell am start -W -n com.fastgallery.local/.ui.folders.FoldersActivity | Out-Null
Start-Sleep -Seconds 3
for ($i = 0; $i -lt 60; $i++) { & $adb shell input swipe 1000 300 1000 950 60 | Out-Null }
Start-Sleep -Milliseconds 800

for ($i = 0; $i -lt 6; $i++) {
    $hit = Hit (Txt) $Target
    if ($hit) { break }
    & $adb shell input swipe 1000 900 1000 380 400 | Out-Null
    Start-Sleep -Milliseconds 900
}
if (-not $hit) { "找不到 $Target"; exit 1 }

"tap $($hit[0]) $($hit[1])"
& $adb shell input tap $hit[0] $hit[1] | Out-Null
Start-Sleep -Seconds 3

& $adb logcat -d -s FastGalleryPerf | Select-String 'firstOnScreen|firstPage|memhit|l2hit|pin|thumb\.decode' | ForEach-Object { $_.Line } | Select-Object -First 30
