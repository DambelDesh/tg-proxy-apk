@echo off
setlocal
cd /d "%~dp0"
cargo test --locked --lib
if errorlevel 1 exit /b 1
call build_so.bat
if errorlevel 1 exit /b 1
call gradlew.bat :app:assembleUniversalDebug --no-daemon
if errorlevel 1 exit /b 1
echo APK: app\build\outputs\apk\universal\debug\app-universal-debug.apk
exit /b 0
