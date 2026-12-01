@echo off
rem Double-click: patches TikTok on this computer and installs it on the phone connected by USB.
rem Works on its own: without patch-tiktok.ps1 next to it, downloads the latest one.
setlocal
rem Started from a PowerShell 7 console, Windows PowerShell would inherit PS7 module paths and break.
set "PSModulePath="
set "PS1=%~dp0patch-tiktok.ps1"
if exist "%PS1%" goto run
set "PS1=%LOCALAPPDATA%\tiktok-region-fix\patch-tiktok.ps1"
if not exist "%LOCALAPPDATA%\tiktok-region-fix" mkdir "%LOCALAPPDATA%\tiktok-region-fix"
echo Downloading the patch script...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ProgressPreference='SilentlyContinue'; [Net.ServicePointManager]::SecurityProtocol='Tls12'; Invoke-WebRequest -UseBasicParsing 'https://github.com/viteax/tiktok-region-fix/releases/latest/download/patch-tiktok.ps1' -OutFile $env:PS1"
if errorlevel 1 (
  echo Could not download the script. Check the internet connection.
  pause
  exit /b 1
)
:run
powershell -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %*
pause
