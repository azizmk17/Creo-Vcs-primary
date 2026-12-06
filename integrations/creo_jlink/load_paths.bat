@echo off
rem Called by the build and launch scripts. Export settings to the caller.
set "NEXUS_JLINK_ROOT=%~dp0"
if not defined NEXUS_JLINK_CONFIG set "NEXUS_JLINK_CONFIG=%~dp0machine-paths.conf"
if not exist "%NEXUS_JLINK_CONFIG%" (
    echo ERROR: Could not find the J-Link machine settings at "%NEXUS_JLINK_CONFIG%".
    exit /b 1
)

for /f "usebackq eol=# tokens=1,* delims==" %%A in ("%NEXUS_JLINK_CONFIG%") do (
    if /i "%%A"=="NEXUS_JAVA_HOME" if not defined NEXUS_JAVA_HOME set "NEXUS_JAVA_HOME=%%B"
    if /i "%%A"=="NEXUS_JAVA_RUNTIME_HOME" if not defined NEXUS_JAVA_RUNTIME_HOME set "NEXUS_JAVA_RUNTIME_HOME=%%B"
    if /i "%%A"=="NEXUS_CREO_ROOT" if not defined NEXUS_CREO_ROOT set "NEXUS_CREO_ROOT=%%B"
    if /i "%%A"=="NEXUS_BALLOON_SYMBOL" if not defined NEXUS_BALLOON_SYMBOL set "NEXUS_BALLOON_SYMBOL=%%B"
)

if not defined NEXUS_JAVA_RUNTIME_HOME set "NEXUS_JAVA_RUNTIME_HOME=%NEXUS_JAVA_HOME%"
if defined NEXUS_CREO_ROOT if not defined NEXUS_CREO_COMMON set "NEXUS_CREO_COMMON=%NEXUS_CREO_ROOT%\Common Files"
if defined NEXUS_CREO_COMMON if not defined NEXUS_CREO_START (
    for %%I in ("%NEXUS_CREO_COMMON%\..\Parametric\bin\parametric.bat") do set "NEXUS_CREO_START=%%~fI"
)
set "NEXUS_JLINK_PFC_JAR="
if defined NEXUS_CREO_COMMON set "NEXUS_JLINK_PFC_JAR=%NEXUS_CREO_COMMON%\text\java\pfc.jar"
set "NEXUS_JLINK_CLASSES=%~dp0classes"
set "NEXUS_JLINK_TEXT=%~dp0text"
exit /b 0
