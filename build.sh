#!/bin/bash
# Build lib/arthas-monitor.jar (requires JDK8+ javac/jar)
set -e
BASE="$(cd "$(dirname "$0")" && pwd)"
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/javac}"; JAVAC="${JAVAC:-javac}"
JAR="${JAVA_HOME:+$JAVA_HOME/bin/jar}"; JAR="${JAR:-jar}"
mkdir -p "$BASE/build/classes"
"$JAVAC" -encoding UTF-8 -source 1.8 -target 1.8 -d "$BASE/build/classes" "$BASE/src/Monitor.java"
"$JAR" cfe "$BASE/lib/arthas-monitor.jar" Monitor -C "$BASE/build/classes" .
echo "[OK] built $BASE/lib/arthas-monitor.jar"
