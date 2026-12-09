@echo off
setlocal DisableDelayedExpansion

call "%~dp0compile.bat"
if not errorlevel 1 call "%~dp0run_creo.bat"
set "BALLOON_EXIT=%ERRORLEVEL%"
if not "%BALLOON_EXIT%"=="0" pause
exit /b %BALLOON_EXIT%
