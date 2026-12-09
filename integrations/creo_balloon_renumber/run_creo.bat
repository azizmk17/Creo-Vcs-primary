@echo off
setlocal DisableDelayedExpansion

call "%~dp0load_paths.bat"
if errorlevel 1 exit /b 1
set "BALLOON_JAVA_EXE=%BALLOON_JAVA_RUNTIME_HOME%\bin\java.exe"
if not exist "%BALLOON_JAVA_EXE%" (
    echo ERROR: Java 7 java.exe was not found. Check "%BALLOON_CONFIG%".
    exit /b 1
)
if not exist "%BALLOON_PFC_JAR%" (
    echo ERROR: Creo J-Link pfc.jar was not found. Check "%BALLOON_CONFIG%".
    exit /b 1
)
if not exist "%BALLOON_CREO_START%" (
    echo ERROR: Creo's launcher was not found. Check "%BALLOON_CONFIG%".
    exit /b 1
)
if not exist "%BALLOON_CLASSES%\BalloonRenumber.class" (
    echo ERROR: Run compile.bat first.
    exit /b 1
)

set "PTC_WF_ROOT=%LOCALAPPDATA%\CreoBalloonRenumber\ptc-wf-root"
if not exist "%PTC_WF_ROOT%" mkdir "%PTC_WF_ROOT%" || exit /b 1
for %%I in ("%BALLOON_JAVA_EXE%") do set "PRO_JAVA_COMMAND=%%~sI"
set "CLASSPATH=%BALLOON_CLASSES%;%BALLOON_PFC_JAR%"

rem Creo 3 reads creotk.dat from the startup directory.
powershell.exe -NoProfile -NonInteractive -Command "try { $root = $env:BALLOON_ROOT; $template = [IO.File]::ReadAllText((Join-Path $root 'protk.dat.in')); $registry = $template.Replace('@CLASS_DIR@', $env:BALLOON_CLASSES).Replace('@TEXT_DIR@', $env:BALLOON_TEXT); [IO.File]::WriteAllText((Join-Path $root 'creotk.dat'), $registry, [Text.Encoding]::Default) } catch { Write-Error $_; exit 1 }"
if errorlevel 1 exit /b 1

pushd "%BALLOON_ROOT%" || exit /b 1
echo Starting Creo with the Balloon Renumber J-Link app...
call "%BALLOON_CREO_START%"
set "BALLOON_CREO_EXIT=%ERRORLEVEL%"
popd
exit /b %BALLOON_CREO_EXIT%
