#!/bin/bash
# arthas-monitor Linux 启动壳：定位 Java，交由 lib/arthas-monitor.jar 执行（Java 8+）
set -u
BASE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JAVA_BIN=""
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA_BIN="$JAVA_HOME/bin/java"
elif command -v java >/dev/null 2>&1; then
    JAVA_BIN="$(command -v java)"
elif [ -x "/usr/lib/jvm/java/bin/java" ]; then
    JAVA_BIN="/usr/lib/jvm/java/bin/java"
fi
if [ -z "$JAVA_BIN" ]; then
    echo "[ERROR] 找不到 java，请设置 JAVA_HOME 到完整 JDK8 或将其加入 PATH" >&2
    exit 1
fi
exec "$JAVA_BIN" -Dfile.encoding=UTF-8 -Dmonitor.home="$BASE_DIR" -jar "$BASE_DIR/lib/arthas-monitor.jar" "$@"
