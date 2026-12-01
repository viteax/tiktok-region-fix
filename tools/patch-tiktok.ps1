<#
.SYNOPSIS
  Патчит TikTok модулем TikTok Region Fix на компьютере и ставит на телефон по USB.

.DESCRIPTION
  Быстрее, чем LSPatch на телефоне: патч занимает ~15 секунд, установка – около минуты.
  Подписывает постоянным ключом, поэтому повторный запуск (новый модуль или новый TikTok)
  ставит TikTok поверх старого и вход в аккаунт сохраняется.

  Откуда берётся TikTok:
  - по умолчанию – с самого телефона. Если там уже пропатченный TikTok, из него достаётся
    оригинал (LSPatch хранит его внутри), так что для обновления модуля ничего качать не надо;
  - -From <serial> – с другого телефона по USB (например, где TikTok свежий из Play Маркета);
  - -From <папка> – из папки с APK (base.apk + split_*.apk или один APK).

.EXAMPLE
  .\patch-tiktok.ps1
  .\patch-tiktok.ps1 -From RF8T11A0CQT -Serial R58N12ABCDE
  .\patch-tiktok.ps1 -From D:\apks\tiktok -NoInstall
#>
param(
    [string]$Serial,       # телефон, на который ставить (нужен, только если подключено несколько)
    [string]$From,         # откуда взять TikTok: serial другого телефона или папка с APK
    [string]$Module,       # APK модуля; по умолчанию – последний релиз с GitHub
    [switch]$NoInstall     # только пропатчить, APK останутся в папке
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # Invoke-WebRequest is many times slower with the progress bar
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$Pkg        = 'com.zhiliaoapp.musically'
$Repo       = 'viteax/tiktok-region-fix'
$LSPatchUrl = 'https://github.com/JingMatrix/LSPatch/releases/download/v1.2/lspatch-v1.2-487-release.jar'
$LSPatchSha = 'd238fdc414d121b7fa454d8b4ccf420df3a8c97d563761861ff92bd9c5da2165'
$Cache      = Join-Path $env:LOCALAPPDATA 'tiktok-region-fix'
$Work       = Join-Path $Cache ('run-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))

function Step($text) { Write-Host "`n== $text" -ForegroundColor Cyan }
function Fail($text) { Write-Host "`nОшибка: $text" -ForegroundColor Red; exit 1 }

# Plain .NET, not Get-FileHash: started from a PowerShell 7 console, Windows PowerShell inherits
# PS7's PSModulePath and cannot load the cmdlet.
function Get-Sha256($path) {
    $sha = [Security.Cryptography.SHA256]::Create()
    $stream = [IO.File]::OpenRead($path)
    try { return -join ($sha.ComputeHash($stream) | ForEach-Object { $_.ToString('x2') }) }
    finally { $stream.Dispose(); $sha.Dispose() }
}

function Expand-Zip($zip, $dest) {   # not Expand-Archive: same module-path problem as Get-FileHash
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::ExtractToDirectory($zip, $dest)
}

function Get-File($url, $dest) {
    Write-Host "   скачиваю $url"
    Invoke-WebRequest -Uri $url -OutFile $dest -UseBasicParsing
}

function Find-Adb {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($p in @("$env:USERPROFILE\platform-tools\adb.exe",
                     "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
                     "$Cache\platform-tools\adb.exe")) {
        if (Test-Path $p) { return $p }
    }
    Step 'adb не найден – скачиваю Android platform-tools'
    $zip = Join-Path $Cache 'platform-tools.zip'
    Get-File 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' $zip
    Expand-Zip $zip $Cache
    Remove-Item $zip
    return "$Cache\platform-tools\adb.exe"
}

function Find-Java {
    $candidates = @()
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if ($cmd) { $candidates += $cmd.Source }
    foreach ($pattern in @("$env:ProgramFiles\Eclipse Adoptium\*\bin\java.exe", "$env:ProgramFiles\Java\*\bin\java.exe",
                           "$env:ProgramFiles\Microsoft\jdk-*\bin\java.exe", "$env:ProgramFiles\Zulu\*\bin\java.exe")) {
        $candidates += Get-ChildItem $pattern -ErrorAction SilentlyContinue | ForEach-Object FullName
    }
    $candidates += Get-ChildItem "$Cache\jre\*\bin\java.exe" -ErrorAction SilentlyContinue | ForEach-Object FullName
    foreach ($java in $candidates) {
        $v = (Invoke-Native $java @('-version')).Out
        if ($v -match 'version "(\d+)') { if ([int]$Matches[1] -ge 21) { return $java } }
    }
    # LSPatch needs Java 21+. Nothing to install system-wide: a portable JRE goes into the cache folder.
    Step 'Java 21 не найдена – скачиваю переносную (~50 МБ, в систему не ставится)'
    $asset = (Invoke-RestMethod -UseBasicParsing ('https://api.adoptium.net/v3/assets/latest/21/hotspot' +
              '?architecture=x64&image_type=jre&os=windows&vendor=eclipse'))[0].binary.package
    $zip = Join-Path $Cache $asset.name
    Get-File $asset.link $zip
    if ((Get-Sha256 $zip) -ne $asset.checksum.ToLower()) {
        Remove-Item $zip
        Fail 'у скачанной Java не та контрольная сумма. Запустите ещё раз.'
    }
    Expand-Zip $zip "$Cache\jre"
    Remove-Item $zip
    $java = Get-ChildItem "$Cache\jre\*\bin\java.exe" | Select-Object -First 1 -ExpandProperty FullName
    if (-not $java) { Fail 'не удалось распаковать Java' }
    return $java
}

function Get-LSPatch {
    $jar = Join-Path $Cache 'lspatch-487.jar'
    if (-not (Test-Path $jar)) { Get-File $LSPatchUrl $jar }
    $hash = Get-Sha256 $jar
    if ($hash -ne $LSPatchSha) {
        Remove-Item $jar
        Fail "у скачанного LSPatch не та контрольная сумма ($hash). Запустите ещё раз."
    }
    return $jar
}

function Get-ModuleApk {
    if ($Module) {
        if (-not (Test-Path $Module)) { Fail "нет файла модуля $Module" }
        return (Resolve-Path $Module).Path
    }
    # Not /releases/latest: right after a release it kept returning the previous one for minutes.
    $releases = Invoke-RestMethod "https://api.github.com/repos/$Repo/releases?per_page=20" -UseBasicParsing `
        -Headers @{ 'Cache-Control' = 'no-cache'; 'Accept' = 'application/vnd.github+json' }
    $release = $releases | Where-Object { -not $_.draft -and -not $_.prerelease } |
        Sort-Object { [datetime]$_.published_at } -Descending | Select-Object -First 1
    $asset = $release.assets | Where-Object { $_.name -like 'tiktok-region-fix-*.apk' } | Select-Object -First 1
    if (-not $asset) { Fail "в последнем релизе $Repo нет APK модуля" }
    Write-Host "   модуль $($release.tag_name)" -ForegroundColor Green
    $dest = Join-Path $Work $asset.name
    Get-File $asset.browser_download_url $dest
    return $dest
}

# Runs a native tool and returns its exit code and combined output.
# Under 'Stop', Windows PowerShell 5.1 turns any stderr line of a native tool into a terminating error.
function Invoke-Native([string]$Exe, [string[]]$Arguments) {
    $ErrorActionPreference = 'Continue'
    $out = & $Exe @Arguments 2>&1 | ForEach-Object { "$_" }
    return @{ Code = $LASTEXITCODE; Out = ($out -join "`n") }
}

function Invoke-Adb([string]$Device, [string[]]$Arguments) {
    return Invoke-Native $script:Adb (@('-s', $Device) + $Arguments)
}

function Get-Devices {
    Invoke-Native $script:Adb @('start-server') | Out-Null
    $lines = (Invoke-Native $script:Adb @('devices')).Out -split "`n" | Select-Object -Skip 1 | Where-Object { $_ -match '\S' }
    $ready = @(); $unauthorized = @()
    foreach ($l in $lines) {
        $parts = $l -split '\s+'
        if ($parts[1] -eq 'device') { $ready += $parts[0] }
        elseif ($parts[1] -eq 'unauthorized') { $unauthorized += $parts[0] }
    }
    return @{ Ready = $ready; Unauthorized = $unauthorized }
}

function Select-Target {
    $d = Get-Devices
    if ($Serial) {
        if ($d.Ready -contains $Serial) { return $Serial }
        Fail "телефон $Serial не подключён (подключены: $($d.Ready -join ', '))"
    }
    if ($d.Unauthorized.Count -gt 0 -and $d.Ready.Count -eq 0) {
        Fail 'на телефоне нужно разрешить отладку: разблокируйте его и нажмите «Разрешить» в окне «Разрешить отладку по USB?»'
    }
    if ($d.Ready.Count -eq 0) {
        Fail ("телефон не найден. Подключите его кабелем и включите отладку по USB:`n" +
              "  Настройки → Сведения о телефоне → Сведения о ПО → 7 раз нажать «Номер сборки»,`n" +
              "  потом Настройки → Параметры разработчика → Отладка по USB.")
    }
    # -From <serial> is the source phone, so do not pick it as the target by accident
    $targets = @($d.Ready | Where-Object { $_ -ne $From })
    if ($targets.Count -eq 1) { return $targets[0] }
    Fail "подключено несколько телефонов ($($d.Ready -join ', ')) – укажите нужный: -Serial <serial>"
}

function Get-BaseApk($dir) {
    $base = @(Get-ChildItem $dir -Filter *.apk | Where-Object { $_.Name -notlike 'split_*' })
    if ($base.Count -ne 1) { Fail "в $dir должен быть ровно один основной APK (не split_*), нашлось: $($base.Count)" }
    return $base[0].FullName
}

# A patched TikTok keeps the original apk inside; patching the patched one would nest the loader twice.
function Restore-Original($apk) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($apk)
    try {
        $entry = $zip.GetEntry('assets/lspatch/origin.apk')
        if (-not $entry) { return }
        Write-Host '   TikTok уже пропатчен – достаю из него оригинал'
        $tmp = "$apk.origin"
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $tmp, $true)
    } finally { $zip.Dispose() }
    Remove-Item $apk
    Move-Item $tmp (Join-Path (Split-Path $apk) 'base.apk')
}

function Get-TikTok($dir) {
    New-Item -ItemType Directory -Force $dir | Out-Null
    $source = if ($From) { $From } else { $script:Target }
    if ($From -and (Test-Path $From -PathType Container)) {
        Write-Host "   из папки $From"
        Copy-Item (Join-Path $From '*.apk') $dir
    } else {
        if ((Get-Devices).Ready -notcontains $source) { Fail "телефон $source не подключён" }
        Write-Host "   с телефона $source"
        $r = Invoke-Adb $source @('shell', 'pm', 'path', $Pkg)
        $paths = @($r.Out -split "`n" | Where-Object { $_ -like 'package:*' } | ForEach-Object { $_.Substring(8).Trim() })
        if ($paths.Count -eq 0) {
            Fail "на телефоне $source нет TikTok. Установите его из Play Маркета и запустите скрипт снова."
        }
        foreach ($p in $paths) {
            $r = Invoke-Adb $source @('pull', $p, $dir)
            if ($r.Code -ne 0) { Fail "не удалось скачать $p с телефона:`n$($r.Out)" }
        }
    }
    Restore-Original (Get-BaseApk $dir)
    $apks = @(Get-ChildItem $dir -Filter *.apk)
    $mb = [int](($apks | Measure-Object Length -Sum).Sum / 1MB)
    Write-Host "   $($apks.Count) APK, $mb МБ"
}

function Install-Patched($apks) {
    Write-Host '   если телефон спросит про Play Защиту – нажмите «Всё равно установить»'
    $r = Invoke-Adb $script:Target (@('install-multiple', '-r') + $apks)
    if ($r.Out -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE|signatures do not match') {
        Write-Host ("`nTikTok на телефоне подписан другим ключом (он из Play Маркета или пропатчен на телефоне)." +
                    "`nЕго нужно один раз удалить – данные TikTok сотрутся, войти в аккаунт придётся заново." +
                    "`nДальше обновления через этот скрипт будут ставиться поверх, вход сохранится.") -ForegroundColor Yellow
        $answer = Read-Host 'Удалить TikTok и поставить пропатченный? [y/N]'
        if ($answer -notmatch '^(y|д)') { Fail 'отменено, на телефоне ничего не изменилось' }
        $u = Invoke-Adb $script:Target @('uninstall', $Pkg)
        if ($u.Code -ne 0) { Fail "не удалось удалить TikTok:`n$($u.Out)" }
        $r = Invoke-Adb $script:Target (@('install-multiple') + $apks)
    }
    if ($r.Out -match 'INSTALL_FAILED_VERSION_DOWNGRADE') {
        Fail 'на телефоне TikTok новее, чем тот, что патчим. Возьмите свежий: -From <телефон или папка с новым TikTok>.'
    }
    if ($r.Code -ne 0 -or $r.Out -notmatch 'Success') { Fail "установка не удалась:`n$($r.Out)" }
}

# ---------------------------------------------------------------------------

New-Item -ItemType Directory -Force $Work | Out-Null
Step 'Проверяю инструменты'
$script:Adb = Find-Adb
$java = Find-Java
$jar = Get-LSPatch
Write-Host "   adb:  $script:Adb`n   java: $java"

# The target phone is needed to install, and also as the TikTok source when -From is not given.
if (-not $NoInstall -or -not $From) {
    $script:Target = Select-Target
    if (-not $NoInstall) { Write-Host "   ставить на: $script:Target" }
}

Step 'Беру модуль'
$moduleApk = Get-ModuleApk

Step 'Беру TikTok'
$src = Join-Path $Work 'tiktok'
Get-TikTok $src

Step 'Патчу'
$out = Join-Path $Work 'patched'
$inputs = @(Get-ChildItem $src -Filter *.apk | ForEach-Object FullName)
$watch = [Diagnostics.Stopwatch]::StartNew()
$r = Invoke-Native $java (@('-jar', $jar) + $inputs + @('-m', $moduleApk, '-l', '2', '-o', $out, '-f'))
if ($r.Code -ne 0) { Fail "LSPatch не справился:`n$((($r.Out -split "`n") | Select-Object -Last 20) -join "`n")" }
$patched = @(Get-ChildItem $out -Filter *.apk | ForEach-Object FullName)
Write-Host "   готово за $([int]$watch.Elapsed.TotalSeconds) с: $($patched.Count) APK"

if ($NoInstall) {
    Write-Host "`nПропатченные APK: $out" -ForegroundColor Green
    exit 0
}

Step 'Ставлю на телефон (около минуты)'
Install-Patched $patched
Remove-Item $Work -Recurse -Force

Write-Host "`nГотово. Включите VPN и откройте TikTok." -ForegroundColor Green
