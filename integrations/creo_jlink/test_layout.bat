@echo off
setlocal
set "JDK_HOME=C:\Program Files\Java\jdk1.7.0_80"
set "ROOT=%~dp0"
set "OUTPUT=%ROOT%classes"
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
