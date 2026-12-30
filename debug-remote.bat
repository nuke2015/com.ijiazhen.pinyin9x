@echo off
echo ===== Building T9IME... =====
call "%~dp0gradlew-remote.bat" assembleDebug
if %errorlevel% equ 0 (
    echo ===== Build Success! =====
) else (
    echo ===== Build Failed! =====
)
pause
