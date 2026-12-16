@echo off
chcp 65001 >nul
setlocal
set "BASE_DIR=%~dp0.."
set "JAVA_BIN="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
if not defined JAVA_BIN for %%I in (java.exe) do set "JAVA_BIN=%%~$PATH:I"
if not defined JAVA_BIN (
  echo [ERROR] java.exe not found. Set JAVA_HOME to a full JDK8 or add java to PATH. 1>&2
  exit /b 1
)
"%JAVA_BIN%" -Dfile.encoding=UTF-8 -Dmonitor.home="%BASE_DIR%" -jar "%BASE_DIR%\lib\arthas-monitor.jar" %*
exit /b %ERRORLEVEL%
