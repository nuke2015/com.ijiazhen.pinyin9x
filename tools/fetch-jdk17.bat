@echo off
rem [JDK-2026-09-28] Download Temurin 17 zip into tools\jdk via China mirrors. No system JAVA_HOME.
set "ROOT=%~dp0jdk"
set "CUR=%ROOT%\current"
set "ZIP=%ROOT%\OpenJDK17U-jdk_x64_windows_hotspot_17.0.20.1_1.zip"
set "NAME=OpenJDK17U-jdk_x64_windows_hotspot_17.0.20.1_1.zip"

if exist "%CUR%\bin\java.exe" exit /b 0
for /d %%D in ("%ROOT%\jdk-17*") do (
    if exist "%%D\bin\java.exe" exit /b 0
)

if not exist "%ROOT%" mkdir "%ROOT%"

set "NEED_DL=1"
if exist "%ZIP%" (
    for %%F in ("%ZIP%") do (
        if %%~zF GEQ 10000000 set "NEED_DL=0"
    )
)

if "%NEED_DL%"=="1" (
    echo Downloading JDK 17 portable zip...
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0fetch-jdk17.ps1" "%ZIP%" "%NAME%"
)

if not exist "%ZIP%" (
    echo ERROR: JDK zip download failed.
    exit /b 1
)

echo Extracting JDK 17...
tar.exe -xf "%ZIP%" -C "%ROOT%"
if errorlevel 1 (
    powershell -NoProfile -ExecutionPolicy Bypass -Command "Expand-Archive -LiteralPath '%ZIP%' -DestinationPath '%ROOT%' -Force"
)

for /d %%D in ("%ROOT%\jdk-17*") do (
    if exist "%%D\bin\java.exe" (
        if exist "%CUR%" rmdir "%CUR%" >nul 2>&1
        mklink /J "%CUR%" "%%D" >nul 2>&1
        if not exist "%CUR%\bin\java.exe" xcopy /E /I /Y "%%D" "%CUR%" >nul
        echo JDK ready: %%D
        exit /b 0
    )
)
if exist "%CUR%\bin\java.exe" (
    echo JDK ready: %CUR%
    exit /b 0
)

echo ERROR: JDK extract failed.
exit /b 1
