@echo off
cd /d "%~dp0"

set PORT=8765
set URL=http://127.0.0.1:%PORT%/index.html

where python >nul 2>&1
if %errorlevel% neq 0 (
    echo [ERROR] Python not found. Please install Python and add it to PATH.
    pause
    exit /b
)

if not exist "pinyin_dict.db" (
    echo [ERROR] pinyin_dict.db not found in tools folder.
    pause
    exit /b
)

echo ===== Pinyin9x index.html Demo =====
echo Serving folder: %~dp0
echo Using db: pinyin_dict.db (tools folder, read-only)
echo Opening browser: %URL%
echo Copy to app\src\main\assets\ manually after verification.
echo Close this window to stop the server.
echo.
start "" "%URL%"
python -m http.server %PORT% --bind 127.0.0.1
if %errorlevel% neq 0 (
    echo [ERROR] Server failed to start. Port %PORT% may be in use.
    pause
)
