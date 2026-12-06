@echo off
setlocal DisableDelayedExpansion
call "%~dp0load_paths.bat"
if errorlevel 1 exit /b 1
set "JDK_HOME=%NEXUS_JAVA_HOME%"
set "ROOT=%~dp0"
set "OUTPUT=%NEXUS_JLINK_CLASSES%"
if not exist "%JDK_HOME%\bin\javac.exe" (
    echo ERROR: Java 7 javac.exe was not found at %JDK_HOME%\bin\javac.exe
    exit /b 1
)
if not exist "%OUTPUT%" mkdir "%OUTPUT%"
"%JDK_HOME%\bin\javac.exe" -source 1.7 -target 1.7 -Xlint:all -d "%OUTPUT%" ^
    "%ROOT%src\NexusBalloonCharacteristic.java" ^
    "%ROOT%src\NexusBalloonLayout.java" ^
    "%ROOT%test\NexusBalloonLayoutTest.java"
if errorlevel 1 exit /b 1
"%JDK_HOME%\bin\java.exe" -cp "%OUTPUT%" NexusBalloonLayoutTest
exit /b %ERRORLEVEL%
