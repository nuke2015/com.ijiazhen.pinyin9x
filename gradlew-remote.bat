@if "%DEBUG%"=="" @echo off
rem [JDK-2026-09-28] Gradle 8.9 only. Ignore system JAVA_HOME. Always use project JDK 17.
if "%OS%"=="Windows_NT" setlocal

set DIRNAME=%~dp0
if "%DIRNAME%"=="" set DIRNAME=.
set APP_BASE_NAME=%~n0
set APP_HOME=%DIRNAME%
for %%i in ("%APP_HOME%") do set APP_HOME=%%~fi

set DEFAULT_JVM_OPTS="-Xmx64m" "-Xms64m"
set "JAVA_HOME="
set "JAVA_EXE="

if exist "%APP_HOME%\tools\jdk\current\bin\java.exe" (
    set "JAVA_HOME=%APP_HOME%\tools\jdk\current"
    goto foundJdk
)

for /d %%D in ("%APP_HOME%\tools\jdk\jdk-17*") do (
    if exist "%%D\bin\java.exe" (
        set "JAVA_HOME=%%D"
        goto foundJdk
    )
)

echo JDK 17 not found. Fetching from China mirrors...
call "%APP_HOME%\tools\fetch-jdk17.bat"
if exist "%APP_HOME%\tools\jdk\current\bin\java.exe" (
    set "JAVA_HOME=%APP_HOME%\tools\jdk\current"
    goto foundJdk
)
for /d %%D in ("%APP_HOME%\tools\jdk\jdk-17*") do (
    if exist "%%D\bin\java.exe" (
        set "JAVA_HOME=%%D"
        goto foundJdk
    )
)

echo.
echo ERROR: Gradle 8.9 needs JDK 17. Auto download failed.
echo Put JDK 17 at %APP_HOME%\tools\jdk\current
goto fail

:foundJdk
set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
set "PATH=%JAVA_HOME%\bin;%PATH%"
echo Using JAVA_HOME=%JAVA_HOME%
"%JAVA_EXE%" -version
if errorlevel 1 goto fail

set CLASSPATH=%APP_HOME%\gradle\wrapper\gradle-wrapper.jar
"%JAVA_EXE%" %DEFAULT_JVM_OPTS% %JAVA_OPTS% %GRADLE_OPTS% "-Dorg.gradle.java.home=%JAVA_HOME%" "-Dorg.gradle.appname=%APP_BASE_NAME%" -classpath "%CLASSPATH%" org.gradle.wrapper.GradleWrapperMain %*
if %ERRORLEVEL% equ 0 goto mainEnd

:fail
set EXIT_CODE=%ERRORLEVEL%
if "%EXIT_CODE%"=="" set EXIT_CODE=1
if %EXIT_CODE% equ 0 set EXIT_CODE=1
if not ""=="%GRADLE_EXIT_CONSOLE%" exit %EXIT_CODE%
exit /b %EXIT_CODE%

:mainEnd
if "%OS%"=="Windows_NT" endlocal
