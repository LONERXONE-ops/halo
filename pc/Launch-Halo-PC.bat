@echo off
cd /d "%~dp0"
if not exist "HaloPC.exe" (
    powershell -ExecutionPolicy Bypass -File "%~dp0build-pc.ps1"
)
start "" "%~dp0HaloPC.exe"
