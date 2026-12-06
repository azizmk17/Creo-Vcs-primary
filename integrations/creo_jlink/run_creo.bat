@echo off
setlocal DisableDelayedExpansion

call "%~dp0load_paths.bat"
if errorlevel 1 exit /b 1
set "JAVA_EXE=%NEXUS_JAVA_RUNTIME_HOME%\bin\java.exe"
set "PFC_JAR=%NEXUS_JLINK_PFC_JAR%"
set "CREO_LAUNCHER=%NEXUS_CREO_START%"
set "BRIDGE_FILE=%LOCALAPPDATA%\CreoVCS\bridge.json"
if defined NEXUS_CREO_BRIDGE_FILE set "BRIDGE_FILE=%NEXUS_CREO_BRIDGE_FILE%"
set "PTC_WF_ROOT=%LOCALAPPDATA%\CreoVCS\ptc-wf-root"

if not exist "%JAVA_EXE%" (
    echo ERROR: Java 7 was not found at:
    echo   "%JAVA_EXE%"
    echo Check NEXUS_JAVA_RUNTIME_HOME in "%NEXUS_JLINK_CONFIG%".
    pause
    exit /b 1
)

if not exist "%PFC_JAR%" (
    echo ERROR: Creo 3.0 J-Link pfc.jar was not found at:
    echo   "%PFC_JAR%"
    echo Check NEXUS_CREO_ROOT in "%NEXUS_JLINK_CONFIG%".
    pause
    exit /b 1
)

if not exist "%CREO_LAUNCHER%" (
    echo ERROR: Creo 3.0 launcher was not found at:
    echo   "%CREO_LAUNCHER%"
    echo Check NEXUS_CREO_ROOT in "%NEXUS_JLINK_CONFIG%".
    pause
    exit /b 1
)

if not exist "%NEXUS_JLINK_CLASSES%\NexusJLink.class" (
    echo ERROR: Nexus J-Link is not compiled. Run compile.bat first.
    pause
    exit /b 1
)

if not exist "%BRIDGE_FILE%" (
    echo WARNING: Nexus is not currently exposing its Creo bridge.
    echo Start Nexus, sign in, and select a product version before using the Nexus PDM menu.
    echo.
)

if not exist "%PTC_WF_ROOT%" mkdir "%PTC_WF_ROOT%"

rem Match the short executable path preferred by older Creo installations.
for %%I in ("%JAVA_EXE%") do set "PRO_JAVA_COMMAND=%%~sI"
set "CLASSPATH=%NEXUS_JLINK_CLASSES%;%PFC_JAR%"

rem Creo 3 accepts creotk.dat in the startup directory. Resolve the template
rem here so Creo receives absolute paths regardless of where the repo lives.
powershell.exe -NoProfile -NonInteractive -Command "try { $root = $env:NEXUS_JLINK_ROOT; $template = [IO.File]::ReadAllText((Join-Path $root 'protk.dat.in')); $registry = $template.Replace('@CLASS_DIR@', $env:NEXUS_JLINK_CLASSES).Replace('@TEXT_DIR@', $env:NEXUS_JLINK_TEXT); [IO.File]::WriteAllText((Join-Path $root 'creotk.dat'), $registry, [Text.Encoding]::Default) } catch { Write-Error $_; exit 1 }"
if errorlevel 1 exit /b 1

pushd "%NEXUS_JLINK_ROOT%" || exit /b 1
echo Starting Creo with Nexus PDM J-Link from "%CD%"...
call "%CREO_LAUNCHER%"
set "CREO_EXIT=%ERRORLEVEL%"
popd
exit /b %CREO_EXIT%
