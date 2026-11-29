# 发版脚本：bump 版本号 -> 打 tag -> 构建 -> 发 GitHub Release
#
# 用法：
#   .\tools\release.ps1 -Version 0.1.1          # 正式发版
#   .\tools\release.ps1 -Version 0.1.1 -DryRun  # 只 bump + 构建，不发 Release
#
# 版本号只有一个真源：app/app/build.gradle.kts 里的 versionName。
# versionCode 每次发版自动 +1（Android 用它判断谁更新，必须递增）。
#
# 这个脚本不签正式 keystore —— 产物用 debug key（见 build.gradle.kts 注释）。
# 要做正式分发，先配好 signingConfigs 再跑。

param(
    [Parameter(Mandatory = $true)][string]$Version,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$gradle = Join-Path $root 'app\app\build.gradle.kts'

if ($Version -notmatch '^\d+\.\d+\.\d+$') {
    throw "版本号要形如 0.1.1，收到: $Version"
}

# ---------- 1) bump ----------
$text = Get-Content $gradle -Raw
$mCode = [regex]::Match($text, 'versionCode\s*=\s*(\d+)')
$mName = [regex]::Match($text, 'versionName\s*=\s*"([^"]+)"')
if (-not $mCode.Success -or -not $mName.Success) {
    throw "在 build.gradle.kts 里找不到 versionCode / versionName"
}

$oldCode = [int]$mCode.Groups[1].Value
$oldName = $mName.Groups[1].Value
$newCode = $oldCode + 1

$text = $text.Replace($mCode.Value, "versionCode = $newCode")
$text = $text.Replace($mName.Value, "versionName = `"$Version`"")
Set-Content -Path $gradle -Value $text -NoNewline -Encoding UTF8

Write-Host "版本号: $oldName ($oldCode) -> $Version ($newCode)"

# ---------- 2) 构建 ----------
# syncDesignUi 有时会误判 UP-TO-DATE，强制清一次生成目录
Remove-Item (Join-Path $root 'app\app\build\generated\uiAssets') -Recurse -Force -ErrorAction SilentlyContinue

$env:JAVA_HOME = "C:\Program Files\Java\jdk-21.0.11"
Push-Location (Join-Path $root 'app')
try {
    & .\gradlew.bat :app:assembleRelease --console=plain
    if ($LASTEXITCODE -ne 0) { throw "构建失败" }
} finally {
    Pop-Location
}

$apk = Join-Path $root 'app\app\build\outputs\apk\release\app-release.apk'
if (-not (Test-Path $apk)) { throw "找不到产物: $apk" }
$sizeMB = [math]::Round((Get-Item $apk).Length / 1MB, 1)
Write-Host "产物: $apk ($sizeMB MB)"

if ($DryRun) {
    Write-Host "DryRun：已 bump 并构建，未打 tag、未发 Release"
    exit 0
}

# ---------- 3) tag + Release ----------
$tag = "v$Version"
Push-Location $root
try {
    git add app/app/build.gradle.kts
    git commit -m "chore(release): $tag" --quiet
    git tag -f $tag
    git push origin master
    git push origin $tag --force
    gh release create $tag $apk --title "SoPlayer $tag" --generate-notes
} finally {
    Pop-Location
}

Write-Host "完成: $tag"
