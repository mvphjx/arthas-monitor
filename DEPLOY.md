# arthas-monitor 发布包与部署说明

## 0. 发布包放在哪里

**发布包不进 Git 仓库。** 仓库只放源码；`release/` 已被 `.gitignore` 忽略。原因是单个压缩包约 18 MB（内含 Arthas 3.7.1 离线包），进 Git 会让仓库历史无限膨胀，且每次改配置都要重新提交大二进制。

发布包放在 GitHub 仓库的 **Releases**：

```
https://github.com/mvphjx/arthas-monitor/releases
```

每个版本一个 Release，绑定一个 tag（如 `v1.1.0`），附带 3 个资产：

| 资产 | 用途 |
|---|---|
| `arthas-monitor-<版本>.tar.gz` | Linux 部署（目标机使用） |
| `arthas-monitor-<版本>.zip` | Windows 部署 |
| `arthas-monitor-<版本>-checksums.txt` | 两个压缩包的 SHA256，下载后先校验 |

包内还有一个 `SHA256SUMS`，是包内每个文件的校验清单，解压后在目录内执行 `sha256sum -c SHA256SUMS` 可校验文件未被破坏。它和上面的 `-checksums.txt` 不是一回事：前者校验包内文件，后者校验下载到的压缩包本身。

固定下载直链格式（运维脚本可直接引用）：

```
https://github.com/mvphjx/arthas-monitor/releases/download/v1.1.0/arthas-monitor-1.1.0.tar.gz
```

## 1. 维护者：如何发布一个新版本

当前环境没有 `gh` CLI，也没有 GitHub token，但有 Git 凭据管理器（push 已验证可用）。**源码commit/push 和 Release 资产上传是两件事**：前者用 git，后者必须在 GitHub 网页完成（或装 `gh` + token 后用命令行）。

### 1.1 本地构建打包

```bash
cd <研发目录>/arthas-monitor
# 1) 改 VERSION、README、源码，提交并推送
git add -A && git commit -m "..." && git push origin main

# 2) 用 JDK8 重编译 jar（build.sh 会覆盖 lib/arthas-monitor.jar）
JAVA_HOME=/d/Program/java/jdk1.8.0_05_X64 bash build.sh

# 3) 生成 tar.gz / zip / SHA256SUMS / checksums.txt 到 release/
#    （按本仓库打包脚本；打包内容见第 2 节的目录结构）
cd release && sha256sum arthas-monitor-<版本>.tar.gz arthas-monitor-<版本>.zip \
  > arthas-monitor-<版本>-checksums.txt

# 4) 本地自检：包内文件清单 + 包本身校验和
tar xzf arthas-monitor-<版本>.tar.gz -C /tmp
cd /tmp/arthas-monitor && sha256sum -c SHA256SUMS
```

> 注意：如果改了 `src/Monitor.java` 但忘记重编译，发布的包会带旧 jar。jar 也被 Git 跟踪，要一并 commit。

### 1.2 打 tag 并推送

```bash
git tag v1.1.0
git push origin v1.1.0
```

### 1.3 网页上传资产（推荐，无需 token）

1. 打开 https://github.com/mvphjx/arthas-monitor/releases/new
2. Tag 选 `v1.1.0`，标题填 `arthas-monitor v1.1.0`，写清变更点
3. 把 `release/` 下的 3 个文件拖进附件区：`.tar.gz`、`.zip`、`-checksums.txt`
4. 点 Publish release

### 1.4 可选：命令行创建 Release（需先装 gh 并登录）

```bash
gh auth login
gh release create v1.1.0 \
  release/arthas-monitor-1.1.0.tar.gz \
  release/arthas-monitor-1.1.0.zip \
  release/arthas-monitor-1.1.0-checksums.txt \
  --title "arthas-monitor v1.1.0" --notes "变更说明"
```

## 2. 发布包内容

解压后顶层目录为 `arthas-monitor/`：

```
arthas-monitor/
├── README.md  DEPLOY-equivalent (README 内含使用说明)  VERSION
├── bin/monitor.sh | monitor.bat     启停入口
├── conf/monitor.properties           主配置（ Arthas 端口/认证、周期、日志轮转）
├── profiles/<目标>.watchpoints       监控点 + 顶部 #@ 元数据（端口/启用）
├── lib/arthas-monitor.jar            控制器（Java 8 单 jar）
├── lib/arthas/                       Arthas 3.7.1 离线文件
├── logs/  run/                       运行时生成（日志 / attach 会话）
└── SHA256SUMS                        包内文件校验清单
```

**部署时不要覆盖** `conf/`、`profiles/`、`logs/`、`run/`（这些是现场配置和采集数据），只更新程序文件（`bin/`、`lib/`、`README.md`、`VERSION`）。

## 3. 部署到 Linux 目标机（以 192.168.131.23 为例）

### 3.1 前置条件

- 目标 JVM 为 JDK8 完整 JDK（含 `lib/tools.jar`，仅 JRE 无法 attach）；
- 执行用户对目标 JVM 有权限；root 执行时按 `monitor.runAs=habis` 自动 `su -` 切换；
- 业务端口在监听（如 7940/7950/7960），Arthas 端口（3658-3660、8540/8550/8560）未被占用且与 JDWP（7949/7959/8787）不冲突；
- 目标机已装 `sha256sum`、`tar`、`ss`（`doctor` 会自检）。

### 3.2 下载与校验

```bash
cd /tmp
curl -fL -o arthas-monitor-1.1.0.tar.gz \
  https://github.com/mvphjx/arthas-monitor/releases/download/v1.1.0/arthas-monitor-1.1.0.tar.gz
curl -fL -o arthas-monitor-1.1.0-checksums.txt \
  https://github.com/mvphjx/arthas-monitor/releases/download/v1.1.0/arthas-monitor-1.1.0-checksums.txt
sha256sum -c arthas-monitor-1.1.0-checksums.txt    # 必须 OK
tar xzf arthas-monitor-1.1.0.tar.gz -C /tmp
cd /tmp/arthas-monitor && sha256sum -c SHA256SUMS    # 包内文件逐个 OK
```

> 内网机器不能出外网时，从能上网的机器下载后 `scp` 到目标机 `/tmp`，再做同样的校验。

### 3.3 首次部署

```bash
DEST=/HSHT/Service/arthas-monitor
cp -a /tmp/arthas-monitor "$DEST"
chmod +x "$DEST/bin/monitor.sh"
chown -R habis:habis "$DEST"

cd "$DEST"
./bin/monitor.sh doctor          # 自检：JDK/权限/端口/watchpoints
./bin/monitor.sh validate        # 校验监控点语法
./bin/monitor.sh discover        # 按业务端口发现 PID，确认 7940/7950/7960
./bin/monitor.sh start           # 附加并下发后台任务（幂等）
./bin/monitor.sh status          # 应显示已附加 N/N
tail -f logs/web-perf.log
```

### 3.4 升级（保留现场配置与日志）

```bash
DEST=/HSHT/Service/arthas-monitor
BK=/HSHT/backup/arthas-monitor-$(date +%Y%m%d_%H%M%S)
mkdir -p "$BK" && cp -a "$DEST"/conf "$DEST"/profiles "$DEST"/logs "$DEST"/run "$BK"/

cd "$DEST"
./bin/monitor.sh stop             # 先卸载 agent，避免运行中覆盖 jar
# 只覆盖程序文件，保留 conf/profiles/logs/run
cp -a /tmp/arthas-monitor/bin/.  ./bin/
cp -a /tmp/arthas-monitor/lib/.  ./lib/
cp /tmp/arthas-monitor/README.md /tmp/arthas-monitor/VERSION ./
chmod +x ./bin/monitor.sh && chown -R habis:habis "$DEST"

./bin/monitor.sh doctor && ./bin/monitor.sh validate
./bin/monitor.sh start && ./bin/monitor.sh status
```

升级后业务 JVM 若重启过，必须重新 `start`（类被重新加载，原增强失效）。

### 3.5 回滚

把备份的 `conf/`、`profiles/`、`logs/`、`run/` 拷回，程序文件用上一个版本的 jar/bin 覆盖，再 `stop` → `start`。回滚同样不要动业务进程。

## 4. 部署到 Windows

1. 下载 `.zip` 并解压到无空格路径（如 `C:\arthas-monitor`）；
2. 以与目标 JVM 同用户或管理员权限打开命令行：
   ```bat
   cd C:\arthas-monitor
   bin\monitor.bat discover
   bin\monitor.bat doctor
   bin\monitor.bat start
   bin\monitor.bat status
   bin\monitor.bat stop
   ```
3. 端口发现用 `netstat -ano`，JDK 定位用 PowerShell/WMIC；无 JDK8 时先装完整 JDK（含 `tools.jar`）。

## 5. 配置要点

- **目标发现**：由 `profiles/*.watchpoints` 顶部的 `#@port=` 决定（默认 auto 扫描）；`#@enabled=false` 临时停用，`status` 会标注「已禁用」。默认仓库中 `jboss(7940)`、`web(7950)` 启用，`ws(7960)` 停用。
- **端口**：`#@telnetPort` / `#@httpPort` 指定 Arthas 监听端口；也可在 `conf/monitor.properties` 用 `target.<名称>.arthas.telnetPort` 覆盖。
- **认证**：`arthas.ip=0.0.0.0` 会暴露到所有网卡，务必配合 `arthas.username` / `arthas.password` 并限制网络访问。Web 控制台地址必须带 `?port=`（Arthas 3.7.1 前端硬编码 8563）。
- **监控点**：`类型|类全限定名|方法名|条件/表达式|说明`。`monitor` 周期统计，第 4 段可用 `-c 60` 放稀；`trace` 按 `#cost>300` 抓慢调用树。Arthas 只增强 attach 时已加载的类——若 `start` 提示某类未加载，先跑一次业务再 `restart`。

## 6. 常见问题

| 现象 | 处理 |
|---|---|
| `doctor` 报 `tools.jar` 缺失 | 目标机装完整 JDK8，不是 JRE |
| `start` 后 telnet 端口未监听 | 看 `run/<目标>.attach.log`，确认端口无冲突、进程属主正确 |
| 日志全是 `total=0` | 该周期无调用，属正常；调大观察窗口或确认业务流量 |
| 监控点不生效 | `sc` 预检点名未加载类：跑一次业务再 `restart` |
| 门户「立即抓取」无结果 | 阈值过高或该时段无慢调用；降低阈值/增加次数 |
| 升级后状态异常 | 检查是否漏改 `profiles/` 元数据或忘了 `restart` |

## 7. 现场速查（192.168.131.23）

| 项 | 值 |
|---|---|
| 安装目录 | `/HSHT/Service/arthas-monitor` |
| 属主 | `habis:habis` |
| 业务端口 | jboss 7940 / web 7950 / ws 7960（ws 默认停用） |
| Arthas 端口 | telnet 3659/3658/3660，http 8540/8550/8560 |
| 日志 | `logs/<目标>-perf.log`，超 30MB 轮转 gzip 到 `logs/archive/` |
| 排障 | `run/<目标>.attach.log`（含 `[ERROR]` / `[诊断]` 错误块） |
| 运维门户 | `/monitor.html` 性能监控台、`/log-viewer.html` 日志、`config-manage.html?cfg=monitor_conf` 配置 |
