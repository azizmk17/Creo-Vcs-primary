@echo off
setlocal DisableDelayedExpansion

call "%~dp0load_paths.bat"
if errorlevel 1 exit /b 1
if not exist "%BALLOON_JAVA_HOME%\bin\javac.exe" (
    echo ERROR: Java 7 javac.exe was not found. Check "%BALLOON_CONFIG%".
    exit /b 1
)
if not exist "%BALLOON_PFC_JAR%" (
    echo ERROR: Creo J-Link pfc.jar was not found. Check "%BALLOON_CONFIG%".
    exit /b 1
)

if not exist "%BALLOON_CLASSES%" mkdir "%BALLOON_CLASSES%" || exit /b 1
if not exist "%BALLOON_DIST%" mkdir "%BALLOON_DIST%" || exit /b 1
echo Compiling the Balloon Renumber J-Link app with Java 7...
"%BALLOON_JAVA_HOME%\bin\javac.exe" -source 1.7 -target 1.7 -Xlint:all ^
    -classpath "%BALLOON_PFC_JAR%" -d "%BALLOON_CLASSES%" "%BALLOON_ROOT%src\BalloonRenumber.java"
if errorlevel 1 exit /b 1
"%BALLOON_JAVA_HOME%\bin\jar.exe" cf "%BALLOON_DIST%\balloon-renumber.jar" -C "%BALLOON_CLASSES%" .
if errorlevel 1 exit /b 1
echo Built "%BALLOON_DIST%\balloon-renumber.jar"
exit /b 0
