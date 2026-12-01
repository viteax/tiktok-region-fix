@echo off
rem Double-click: patches TikTok on this computer and installs it on the phone connected by USB.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0patch-tiktok.ps1" %*
pause
