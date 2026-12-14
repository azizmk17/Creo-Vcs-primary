@echo off
setlocal DisableDelayedExpansion

call "%~dp0load_paths.bat"
if errorlevel 1 exit /b 1
set "JDK_HOME=%NEXUS_JAVA_HOME%"
set "PFC_JAR=%NEXUS_JLINK_PFC_JAR%"
set "SOURCE=%~dp0src"
set "OUTPUT=%NEXUS_JLINK_CLASSES%"
set "DIST=%~dp0dist"

if not exist "%JDK_HOME%\bin\javac.exe" (
    echo ERROR: Java 7 javac.exe was not found at:
    echo   "%JDK_HOME%\bin\javac.exe"
    echo Check NEXUS_JAVA_HOME in "%NEXUS_JLINK_CONFIG%".
    exit /b 1
)

if not exist "%PFC_JAR%" (
    echo ERROR: Creo 3.0 J-Link pfc.jar was not found at:
    echo   "%PFC_JAR%"
    echo Check NEXUS_CREO_ROOT in "%NEXUS_JLINK_CONFIG%".
    exit /b 1
)

if not exist "%OUTPUT%" mkdir "%OUTPUT%"
if not exist "%DIST%" mkdir "%DIST%"
del /q "%OUTPUT%\*.class" >nul 2>&1

echo Compiling Nexus PDM J-Link with Java 7...
"%JDK_HOME%\bin\javac.exe" -source 1.7 -target 1.7 -Xlint:all -d "%OUTPUT%" ^
    "%~dp0tools\GenerateNexusIcons.java"
if errorlevel 1 (
    echo ERROR: Icon generator compilation failed.
    exit /b 1
)

"%JDK_HOME%\bin\java.exe" -cp "%OUTPUT%" GenerateNexusIcons "%NEXUS_JLINK_TEXT%\usascii\resource"
if errorlevel 1 (
    echo ERROR: Nexus ribbon icon generation failed.
    exit /b 1
)

"%JDK_HOME%\bin\javac.exe" -source 1.7 -target 1.7 -Xlint:all -classpath "%PFC_JAR%" -d "%OUTPUT%" ^
    "%SOURCE%\MiniJson.java" ^
    "%SOURCE%\NexusDialogs.java" ^
    "%SOURCE%\NexusApiException.java" ^
    "%SOURCE%\NexusApiClient.java" ^
    "%SOURCE%\NexusCreoPaths.java" ^
    "%SOURCE%\NexusSaveGuard.java" ^
    "%SOURCE%\NexusDeliverableExporter.java" ^
    "%SOURCE%\NexusBalloonCharacteristic.java" ^
    "%SOURCE%\NexusBalloonLayout.java" ^
    "%SOURCE%\NexusDrawingExtractor.java" ^
    "%SOURCE%\NexusDrawingCheck.java" ^
    "%SOURCE%\NexusDrawingFormats.java" ^
    "%SOURCE%\NexusDrawingCheckSettings.java" ^
    "%SOURCE%\NexusDrawingValidation.java" ^
    "%SOURCE%\NexusDrawingTablePicker.java" ^
    "%SOURCE%\NexusDrawingTitleTables.java" ^
    "%SOURCE%\NexusDrawingMetadata.java" ^
    "%SOURCE%\NexusBalloonReviewDialog.java" ^
    "%SOURCE%\NexusBallooningService.java" ^
    "%SOURCE%\NexusBalloonEdits.java" ^
    "%SOURCE%\NexusEditGuard.java" ^
    "%SOURCE%\NexusModelMutationGuard.java" ^
    "%SOURCE%\NexusFeatureMutationGuard.java" ^
    "%SOURCE%\NexusSolidMutationGuard.java" ^
    "%SOURCE%\NexusSessionMutationGuard.java" ^
    "%SOURCE%\NexusJLink.java" ^
    "%SOURCE%\NexusParameterChangeGuard.java"

if errorlevel 1 (
    echo ERROR: Compilation failed.
    exit /b 1
)

"%JDK_HOME%\bin\jar.exe" cf "%DIST%\nexus-creo-jlink.jar" -C "%OUTPUT%" .
if errorlevel 1 (
    echo ERROR: JAR creation failed.
    exit /b 1
)

echo Build succeeded:
echo   %DIST%\nexus-creo-jlink.jar
exit /b 0
