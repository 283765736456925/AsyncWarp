@echo off
cd /d "%~dp0"
echo Launching Minecraft 1.21.1 NeoForge Sandbox (AsyncWarp)...
call gradlew.bat runClient --console=plain
pause
