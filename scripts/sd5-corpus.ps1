# SD5 专用语料：造"有 EXIF 内嵌缩略图"的真照片，并推到卡上
#
# 为什么不用现成的 DCIM/FGSD：那批是 2.8KB 的小图（seed.jpg 复制），没有 IFD1 内嵌缩略图，
# SD5 的 ② 快路径永远不会命中，解码顺序占比会全是 0。
#
# 用法：
#   .\scripts\sd5-corpus.ps1                 # 生成 60 张 + 推到卡上
#   .\scripts\sd5-corpus.ps1 -Count 120      # 多造一点
#   .\scripts\sd5-corpus.ps1 -SkipPush       # 只生成，不动卡

param(
    [int]$Count = 60,
    [switch]$SkipPush
)

$ErrorActionPreference = 'Stop'
$adb = 'F:\AndroidDev\sdk\platform-tools\adb.exe'
$card = '/storage/8348-141F'
$photoDir = "$card/DCIM/SD5"
$formatDir = "$card/DCIM/SD5_FMT"
$localDir = 'F:\AndroidDev\testdata\sd5'
$formatSrc = 'F:\AndroidDev\testdata\p8formats'

Push-Location (Split-Path $PSScriptRoot -Parent)
try {
    python scripts\sd5-corpus.py $Count
    if ($SkipPush) { return }

    & $adb shell "mkdir -p $photoDir $formatDir"
    # 单目录 60 张 12MP（约 120MB），push 一次几分钟，别中途 Ctrl+C
    & $adb push "$localDir/." "$photoDir/"
    & $adb push "$formatSrc/." "$formatDir/"

    # 让 MediaProvider 给卡卷入库：入库后 card 行才有 _id，① 的 thumbUri 才可能命中
    & $adb shell "content call --uri content://media --method scan_volume --arg 8348-141F"
    Start-Sleep -Seconds 8

    & $adb shell "ls $photoDir | wc -l; ls $formatDir | wc -l"
}
finally {
    Pop-Location
}
