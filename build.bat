@echo off
rem Build lib\arthas-monitor.jar (requires JDK8+ javac/jar in JAVA_HOME or PATH)
setlocal
set "BASE=%~dp0"
if defined JAVA_HOME (
  set "JAVAC=%JAVA_HOME%\bin\javac.exe"
  set "JAR=%JAVA_HOME%\bin\jar.exe"
) else (
  set "JAVAC=javac"
  set "JAR=jar"
)
if not exist "%BASE%build\classes" mkdir "%BASE%build\classes"
"%JAVAC%" -encoding UTF-8 -source 1.8 -target 1.8 -d "%BASE%build\classes" "%BASE%src\Monitor.java" || exit /b 1
"%JAR%" cfe "%BASE%lib\arthas-monitor.jar" Monitor -C "%BASE%build\classes" . || exit /b 1
echo [OK] built %BASE%lib\arthas-monitor.jar
