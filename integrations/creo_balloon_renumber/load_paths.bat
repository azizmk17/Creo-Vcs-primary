@echo off
rem Called by the build and launch scripts.
set "BALLOON_ROOT=%~dp0"
set "BALLOON_CONFIG=%~dp0machine-paths.conf"
if not exist "%BALLOON_CONFIG%" (
    echo ERROR: J-Link machine settings were not found at "%BALLOON_CONFIG%".
    exit /b 1
)

set "BALLOON_JAVA_HOME="
set "BALLOON_JAVA_RUNTIME_HOME="
set "BALLOON_CREO_ROOT="
for /f "usebackq eol=# tokens=1,* delims==" %%A in ("%BALLOON_CONFIG%") do (
    if /i "%%A"=="BALLOON_JAVA_HOME" set "BALLOON_JAVA_HOME=%%B"
    if /i "%%A"=="BALLOON_JAVA_RUNTIME_HOME" set "BALLOON_JAVA_RUNTIME_HOME=%%B"
    if /i "%%A"=="BALLOON_CREO_ROOT" set "BALLOON_CREO_ROOT=%%B"
)
if not defined BALLOON_JAVA_HOME (
    echo ERROR: Set BALLOON_JAVA_HOME in "%BALLOON_CONFIG%".
    exit /b 1
)
if not defined BALLOON_CREO_ROOT (
    echo ERROR: Set BALLOON_CREO_ROOT in "%BALLOON_CONFIG%".
    exit /b 1
)
if not defined BALLOON_JAVA_RUNTIME_HOME set "BALLOON_JAVA_RUNTIME_HOME=%BALLOON_JAVA_HOME%"
set "BALLOON_PFC_JAR=%BALLOON_CREO_ROOT%\Common Files\text\java\pfc.jar"
set "BALLOON_CREO_START=%BALLOON_CREO_ROOT%\Parametric\bin\parametric.bat"
set "BALLOON_CLASSES=%~dp0classes"
set "BALLOON_DIST=%~dp0dist"
set "BALLOON_TEXT=%~dp0text"
exit /b 0
