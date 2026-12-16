# arthas-monitor 标准化方案（v2 · 按确认边界收敛）

> 分析对象：192.168.131.23 `/HSHT/Service/monitoring`（Arthas 3.7.1）+ 门户 `/HSHT/manage`
> 更新：2026-12-16（按确认的 4 条边界修订）

## 0. 已确认的边界（设计输入）

| # | 确认项 | 对方案的影响 |
|---|---|---|
| 1 | **JDK 自身携带**：接受 Java 8 单 jar，附着使用目标机 JDK8 自带的 tools/attach 能力 | 控制器 `-target 1.8` 零第三方依赖；不额外部署运行时；仅需完整 JDK8（自带 `lib/tools.jar`） |
| 2 | **不常驻、不做进程/服务托管**：这是检测工具，按需执行 | 不做 daemon/watchdog/systemd/WinSW 常驻；一次命令完成 `发现端口→attach→下发任务→退出`；持续采集由**目标 JVM 内的 Arthas 后台 job** 承担 |
| 3 | **arthas-monitor 是监控工具，门户只是 UI** | 核心工具独立交付、可脱离门户运行；对外只约定稳定 CLI/JSON 契约；门户是可选消费方，不反向成为依赖 |
| 4 | **watchpoints 由开发人员维护** | 工具只负责格式规范、加载、校验（类是否已加载等）与执行；不内置通用模板/自动探点/自动发现 |

> 唯一的「持续采集」载体：Arthas 在**业务 JVM 内**的 `>> log &` 后台任务（`job-timeout` 控制）。
> 业务 JVM 重启/发版后增强失效，需重新执行一次 `start`（可由运维/门户一键触发，或外部定时器定期调用幂等的 `start`；属外部触发，不是本工具常驻）。

## 1. 现状功能与实测结论（简要）

- **能力闭环**：`monitor.sh` + `conf/monitor.conf` + `conf/<目标>.watchpoints` + Arthas 3.7.1。按业务端口 `ss -lntp` 反查 JVM PID → `arthas-boot.jar` 交互式会话下发 `monitor/trace/watch/stack ... >> log &` → 持续写 `logs/<目标>-perf.log`；子命令 `start/stop/restart/status/discover/once/capture`。
- **监控点格式**：`类型|类全限定名|方法名|条件/表达式|说明`；`monitor` 输出 total/success/fail/avg-rt/fail-rate；`trace` 超阈值输出逐层耗时树；统一排除 `*EnhancerBySpringCGLIB*`；`sc` 预检类加载。
- **门户 UI**：`monitor.html` 四个页签（慢请求分析、方法统计、立即抓慢请求、监控点配置）+ 启停卡片 + 配置管理；`hsht_monitor_ctl.sh` 补了幂等 start 与端口等待；后端 `hsht_monitor_parse.py` 解析文本日志。
- **实测状态**：JDK 1.8.0_352 可用；三目标 7940:jboss / 7950:web / 7960:ws；分析时业务已重启，3 个目标 Arthas 端口均未监听（符合无守护的按需模型），日志停在 12-15。
- **可保留优点**：端口反查 PID、交互式会话下发后台任务、类预检点名、CGLIB 排除、capture 参数白名单、门户展示/空表折叠。

## 2. 现状问题清单（按标准化目标排序）

1. **平台绑定**：纯 Linux bash，强依赖 `ss/netstat/awk/su/readlink -f/stat -c/du/timeout/grep -a/bash 数组`，Windows 不可用。
2. **硬编码**：`/HSHT/Service/monitoring`、`/HSHT/manage`、默认端口映射 7940/7950/7960↔jboss/web/ws↔3658-3660/8563-8565、`default_name_for_port`、`port_meta` 默认端口、后端 `KNOWN_TARGETS`；程序归属 `classify_program` 写死 `com.hisign.pu.*`。
3. **幂等/冲突**：裸 `monitor.sh start` 重复执行会重复 attach；同一 PID 被多个端口映射时会 attach 多次；自定义目标默认端口 `3660+idx/8565+idx` 可能撞端口；只依赖门户包装脚本兜底。
4. **JDK8 前置未校验**：未校验是否完整 JDK（仅 JRE 无 `tools.jar`）、附着 JDK 与目标 JVM 位数（32/64）是否一致、目标是否禁用 attach、权限是否满足；`JAVA_HOME`/PATH 的 java 未必是目标进程用的 java。
5. **文本解析脆弱**：日志为 80 列折行表格/树形文本，门户按固定列宽与正则解析；Arthas 升级、终端宽度、locale 都可能破坏；`status` 已出现长类名被截断（`com.hisign.pu.as.`）。
6. **日志治理缺失**：README 9.1 声称超 30MB 保留末 3000 行并归档，但 `monitor.sh` 与后端均未实现；空表多（web 约 95%），日志只增不减。
7. **指标维度有限**：只有方法级次数/平均耗时/失败率，无 max/P95/P99，无 JVM 堆/GC/线程/CPU；无告警与时序存储（Arthas monitor 自身限制）。
8. **交付不标准**：无版本号/包结构/校验和/安装说明；目录内混放 tests/backup/run/logs；测试为现场手工脚本，无跨平台回归。

## 3. 标准化目标架构（按确认边界）

```
使用方（可选）：运维 CLI ｜ 门户（可选 UI，薄层） ｜ 外部调度（可选，定时调用幂等 start）
                              │ 统一 CLI / --json
                              ▼
arthas-monitor 核心工具（按需执行，无常驻进程）
  bin/monitor.sh (Linux)   bin/monitor.bat (Windows)
  lib/arthas-monitor.jar   （Java 8，零第三方依赖）
  ├─ 配置加载        conf/monitor.properties（兼容导入旧 monitor.conf）
  ├─ 目标发现        端口→PID（Linux/Windows 适配）→ 校验 java 进程
  ├─ JDK 预检        完整 JDK8/tools.jar、位数、权限、DisableAttach、端口冲突
  ├─ Watchpoints     加载开发维护的 profiles/*.watchpoints + 语法/类加载校验
  ├─ Arthas 驱动     交互式会话下发后台任务 / -c 单命令 / stop / capture
  ├─ 生命周期        幂等 start / stop / restart / status / discover / capture / once
  └─ 输出与治理      raw 日志 + 结构化 metrics/traces + 轮转 + --json 契约
                              │ 随包 Arthas 3.7.1（离线固定版本）
                              ▼
目标业务 JVM（JDK8，不动代码/启动参数/不重启）
  ├─ 后台 job：monitor/trace/watch/stack >> logs/<目标>-perf.log
  └─ Arthas 端口仅监听 127.0.0.1
```

**核心原则**

- **无状态、按需执行**：每次调用独立完成「发现 → 校验 → 附加/操作 → 输出 → 退出」，不驻留进程、不装服务；后台任务由目标 JVM 内 Arthas 托管（`job-timeout`/`-n` 控制上限）。
- **核心与门户解耦**：核心不写死门户路径/页面；对外只提供稳定 CLI 与 `--json` 输出；门户仅调用 CLI 或读取产物。
- **开发维护监控点**：核心只定义 watchpoints 语法与校验规则，内容由开发按应用维护；`start` 输出类加载检查结果。
- **平台差异收敛在一个适配层**：配置、校验、驱动、解析、输出完全共用。

### 3.1 交付包结构

```
arthas-monitor/
├── bin/
│   ├── monitor.sh             # Linux：定位完整 JDK8 → exec java -jar
│   └── monitor.bat            # Windows：chcp 65001 → java -jar
├── lib/
│   ├── arthas-monitor.jar     # 控制器（Java 8，单 jar，无第三方依赖）
│   └── arthas/                # Arthas 3.7.1 离线包（含 async-profiler/so/dll）
├── conf/
│   ├── monitor.properties     # 目标端口/参数/端口分配/轮转等
│   └── programs.properties    # 可选：包前缀 → 程序显示名（替代硬编码）
├── profiles/                  # 开发维护的 watchpoints（每目标一份，可复用）
├── logs/  run/  data/         # 原始日志 / 会话排障 / 结构化产物（运行时创建）
├── VERSION
└── README.md
```

- 解压即用，路径全部相对包目录（可用 `-Dmonitor.home` 或环境变量 `MONITOR_HOME` 指定）。
- 版本号 + 文件校验和（`SHA256SUMS`）；发布包含 Arthas 版本号记录。

### 3.2 统一配置（`conf/monitor.properties`）

```properties
# 目标：业务端口:名称[:profile]  空格分隔；名称决定 watchpoints/日志命名
monitor.targets=7940:jboss 7950:web 7960:ws
# Arthas 端口（可不写：从 3658/8563 起自动分配并做占用/冲突校验；写了下表优先）
target.jboss.arthas.telnetPort=3659
target.jboss.arthas.httpPort=8564
target.web.arthas.telnetPort=3658
target.web.arthas.httpPort=8563
target.ws.arthas.telnetPort=3660
target.ws.arthas.httpPort=8565
# 采集参数
monitor.interval=30
monitor.trace.thresholdMs=300
monitor.excludeClassPattern=*EnhancerBySpringCGLIB*
monitor.backgroundLimit=1000
monitor.onceLimit=30
monitor.jobTimeout=3d
# 目录（相对包目录，支持绝对路径）
monitor.profileDir=profiles
monitor.logDir=logs
monitor.runDir=run
# 日志治理：单文件超过阈值时保留末尾 N 行并归档压缩，最多保留 K 份
monitor.log.maxBytes=30MB
monitor.log.keepTailLines=3000
monitor.log.archiveKeep=3
# Linux：root 执行时切换到目标 JVM 属主（Windows 忽略；留空不切换）
monitor.runAs=habis
# 可选：显式指定附着 JDK（默认自动：Linux /proc/<pid>/exe、Windows 进程路径，回退 JAVA_HOME）
# monitor.javaHome=
```

兼容：提供 `import-legacy` 子命令，读取旧 `monitor.conf`（`MONITOR_TARGETS`、`*_TELNET_PORT`、`*_HTTP_PORT`、阈值/周期等）生成新配置；旧格式 `ENABLED_TARGETS` 映射为默认端口。

### 3.3 Watchpoints 契约（由开发维护）

- 格式保持不变：`类型|类全限定名|方法名|条件/表达式|说明`；支持 `#` 注释/空行；类型限定 `monitor|trace|watch|stack`。
- 放置：`profiles/<profile>.watchpoints`；未写 profile 时默认取目标名称，即 `profiles/<name>.watchpoints`。
- 工具职责：
  - `validate`（并入 `doctor` / `start` 前置）：检查行格式、类型枚举、类/方法字符、条件基本合法性、重复项；
  - `start` 时 `sc` 预检每个类并汇总「监控点类 X/Y 已加载」，未加载点名告警（沿用现机制）；
  - 对引号、空格等易错写法给出明确报错；不自动生成/不内置模板/不猜测方法名。
- 开发维护流程：改 `profiles/*.watchpoints` → 执行 `monitor restart`（或门户重启）→ 查看 start 输出的类加载结果与日志。

### 3.4 跨平台适配层

| 能力 | Linux | Windows |
|---|---|---|
| 端口→PID | 优先纯 Java 读 `/proc/net/tcp`、`/proc/net/tcp6`（解析 inode → 扫描 `/proc/<pid>/fd` 找 `socket:[inode]`）；失败回退 `ss -lntp` / `netstat -lntp` | `netstat -ano -p tcp` 过滤 LISTENING 取 PID；异常时回退 PowerShell `Get-NetTCPConnection -LocalPort P -State Listen`；用 `tasklist`/`jps -lvm` 校验 PID 是 java 进程 |
| 定位目标 java | `readlink /proc/<pid>/exe`，保证附着 JDK 与目标 JVM 同版本/同位数；回退 `JAVA_HOME`、PATH | `wmic process where ProcessId=P get ExecutablePath`（老系统）或 PowerShell `Get-CimInstance Win32_Process`；回退 `JAVA_HOME` |
| 附着权限 | 当前用户=目标用户直接 attach；root 按 `runAs` 用 `su`/`runuser` 切换（避免 root 属主 `.arthas` 文件） | 同用户直接 attach；不同用户需管理员（SeDebugPrivilege）运行；提示服务账户差异 |
| 路径/编码 | UTF-8、LF | `-Dfile.encoding=UTF-8`、CRLF、路径用参数列表传递（不经 shell 拼接） |
| 命令入口 | `bin/monitor.sh <cmd>`（自动找完整 JDK8：`JAVA_HOME` → PATH，校验同目录有 `lib/tools.jar`） | `bin/monitor.bat <cmd>`（同上，找 `jdk\bin\java.exe` 与其上级 `lib\tools.jar`） |

### 3.5 JDK8 自检清单（`doctor`，不通过给出中文原因与修复方式）

1. 控制器运行于 Java 8+（要求 JDK8，已在 1.8.0_352 验证）。
2. 目标 JVM 可被发现为 java 进程；附着用 java 与目标一致（同路径优先/同位数）。
3. 完整 JDK 校验：`<jdk>/lib/tools.jar` 存在（或 `<JAVA_HOME>/lib/tools.jar`）；仅 JRE 明确报错并提示安装 JDK 或配置 `monitor.javaHome`。
4. 目标进程未带 `-XX:+DisableAttachMechanism`（Linux 读 `/proc/<pid>/cmdline`，Windows 读进程命令行）。
5. 权限：Linux 同用户或 root+`runAs` 用户可用；Windows 同用户或管理员。
6. 端口：业务端口已监听；Arthas telnet/http 端口空闲且彼此不冲突、不与业务端口/JDWP 冲突；仅绑定 127.0.0.1。
7. 配置文件与 watchpoints 语法合法；日志/运行目录可写。

### 3.6 CLI 契约（稳定、可被门户/脚本消费）

```
monitor discover [--json]
monitor doctor [目标] [--json]
monitor start [目标] [--json]
monitor stop [目标] [--json]
monitor restart [目标] [--json]
monitor status [目标] [--json]
monitor capture <目标> <类> <方法> [阈值ms] [次数] [超时秒] [--json]
monitor once <目标>
monitor validate [目标]
monitor import-legacy <旧monitor.conf路径>
monitor help | version
```

- `目标` 可用端口或名称；省略=全部。
- 退出码固定：`0` 成功；`1` 失败/参数错误；`2` 部分成功或部分已附加状态（沿用现有门户语义）。
- **幂等**：`start` 内置检测——telnet 端口已监听则判定已附加并跳过（避免重复增强）；需强制重挂用 `restart`。同一 PID 被多个业务端口映射时只 attach 一次，按 PID 聚合避免重复统计。
- **等待就绪**：`start` 等待全部目标 telnet 端口监听才返回（默认 90s）；`stop` 等待释放；`restart` 先 stop 等释放再 start。
- `--json`：每命令向 stdout 输出单一 JSON（带 schema `version`），覆盖 `targets[{port,name,profile,pid,attached,telnetPort,httpPort,log,classesLoaded[{class,loaded}],errors}]` 等；人类可读信息写 stderr 或非 json 模式。
- **按需模型**：命令退出后进程结束，后台监控由目标 JVM 内 Arthas job 继续；业务 JVM 重启后再次执行 `start`（幂等，可被门户或外部定时器安全重复调用）。

### 3.7 产物与解析（核心内置，不依赖门户）

- 原始日志保留：`logs/<目标>-perf.log`（Arthas 原生输出，兼容现有查看习惯与旧门户）。
- 结构化产物（核心内置解析器生成）：
  - `data/metrics.jsonl`：`schema,ts,host,target,port,pid,class,method,total,success,fail,avgMs,failRate,windowSec`；
  - `data/traces.jsonl`：`schema,traceId,ts,host,target,thread,rootClass,rootMethod,rootCostMs,nodes[{class,method,line,selfMs,totalMs,pct,kind}]`；
  - `data/status.json`：最近一次命令/发现结果（host、目标、端口、PID、附加状态、类加载、日志位置、时间）。
- **日志轮转**（补上 README 声称但未实现的能力）：`logs/<目标>-perf.log` 超过 `monitor.log.maxBytes` 时，保留末尾 `keepTailLines` 行回写，其余压缩归档到 `logs/archive/<目标>-perf-YYYYMMDD-HHmmss.log.gz`，最多保留 `archiveKeep` 份；在 `start/status` 调用时检查执行（不引入常驻进程）。
- 程序归属（原 `classify_program` 硬编码）改为 `conf/programs.properties` 包前缀映射，未命中归为「业务代码/框架/JDK」；核心只输出通用 `kind`，门户可自定义展示。

### 3.8 门户（可选 UI）的解耦方式

- 门户保留现有页面能力，但不再假定核心目录/端口/包名：
  - 通过 `monitor --json` 获取目标/状态/发现/类加载结果；通过 `metrics.jsonl`/`traces.jsonl` 或仍读 `logs/*-perf.log` 渲染图表与调用树；
  - 启停、立即抓取只调 CLI（`start/stop/restart/capture --json`），不自己拼命令、不自己解析 `ss`；
  - 配置管理编辑 `monitor.properties` 与 `profiles/*.watchpoints`，保存后由门户调用 `restart`；
  - 原 `hsht_monitor_ctl.sh` 的幂等/等待逻辑收进核心后，门户可退化为薄封装。
- 核心可独立用于无门户服务器。

## 4. 分阶段实施建议

| 阶段 | 范围 | 验收 |
|---|---|---|
| P1（标准化核心，优先） | Java 8 单 jar：配置/旧配置导入、Linux+Windows 端口发现与 JDK 定位、doctor 预检、watchpoints 加载校验、Arthas 交互会话下发与等待就绪、幂等 start/PID 去重/端口冲突校验、stop/restart/status/discover/capture/once、`--json`、日志轮转、metrics/traces 解析、打包脚本与 README | 在 131.23（Linux JDK8）复现现有三目标监控与 capture；在 Windows + JDK8 上对任一 Java 进程按端口跑通 start/status/capture/stop；旧配置导入生成等价新配置 |
| P2（门户适配，可选） | 门户调用新 CLI/JSON 产物，去掉 `/HSHT` 硬编码与文本解析依赖；保留现有页面 | 页面启停、慢请求分析、方法统计、立即抓取与 P1 工具联调通过 |
| P3（能力增强，按需） | JVM 基线指标（堆/GC/线程/CPU）、P95/P99（采样/trace 聚合）、告警、Prometheus 输出 | 独立评估开销后开启 |

**不做项（按确认边界明确排除）**：常驻守护/自动重挂服务；systemd/WinSW 服务托管；自动生成/内置通用 watchpoints 模板；跨主机集中采集平台。

## 5. 仍可细化的小项（不阻塞核心设计）

1. `--json` 字段是否需要与现有门户后端 API 字段完全对齐，还是门户做一层轻量适配。
2. 打包时是否需要在包内预留可选 `jdk/` 目录约定，还是只用系统 `JAVA_HOME`/PATH 自动发现完整 JDK8。
3. 是否保留 `hsht_monitor_ctl.sh` 作为兼容入口壳（内部转发新 CLI）。

## 6. v1.0.0 实现落地与验证结果

按上述确认边界已完成核心工具第一版（源码 `work/arthas_monitor_1323/src/Monitor.java`，发行包 `work/arthas_monitor_1323/dist/arthas-monitor/`，压缩包 `work/arthas_monitor_1323/arthas-monitor-1.0.0.tar.gz`）：

- **单 jar 控制器**：`lib/arthas-monitor.jar`（Java 8 编译，零第三方依赖，约 52KB），随包 `lib/arthas/` 为 Arthas 3.7.1 全套离线文件（约 33MB）。
- **已实现命令**：`discover / doctor / validate / start / stop / restart / status / capture / once / import-legacy / help / version`，全部支持 `--json` 单一 JSON 输出（restart 会聚合 stop/start 输出），退出码 `0/1/2`。
- **跨平台发现**：Linux 优先纯 Java 读 `/proc/net/tcp` + `/proc/<pid>/fd`（无 ss 依赖也工作），回退 ss/netstat/lsof；Windows 用 `netstat -ano`，回退 PowerShell `Get-NetTCPConnection`；JDK 优先取目标进程自身 java（Linux `/proc/<pid>/exe`、Windows CIM/WMIC 进程路径），校验完整 JDK 的 `tools.jar`。
- **幂等与去重**：`start` 检测 telnet 端口已监听则跳过；同一次 `start` 内同一 PID 被多个目标映射时只附加首个；`stop` 幂等；`start` 等待全部 telnet 就绪；`restart` 先停等释放再启。
- **日志治理**：未附加/停止状态下若 `logs/<目标>-perf.log` 超过 `monitor.log.maxBytes`，保留末尾 `keepTailLines` 行并 gzip 归档，保留 `archiveKeep` 份。
- **迁移**：`import-legacy <旧monitor.conf>` 生成新 `monitor.properties` 并复制同目录 `*.watchpoints` 到 `profiles/`（已在旧 conf/watchpoints 实测，18 条监控点全部校验通过）。
- **实测验证**：
  - Linux（192.168.131.23，JDK 1.8.0_352，目标 ws:7960）：`discover/doctor` 正确识别 PID 867162 与目标 JDK；root 自动切 `habis` 执行；`start` 3/3 监控点类已加载、6 个后台任务；4s 后日志出现 6 条 `Affect` 记录；`capture ... AbisSessionWS process` 抓到真实调用树（1.808ms 逐层）；`stop --json` 成功卸载并释放 3660/8565。
  - Windows 8.1 + JDK 1.8.0_05（本机 mock 进程 17950）：`discover` 识别 PID 与 JDK8；`doctor` 通过；`start` 1/1 类、2 任务、5s 周期统计正常写入日志；幂等 `start` 跳过；`capture` 抓到调用树；`restart` 成功；`stop` 后 telnet 端口释放；`monitor.bat version` 正常。
  - 日志轮转（阈值 200B、保留 10 行）：生成 `logs/archive/mock-perf-*.log.gz`，主日志保留末尾行。
- **尚未包含（后续迭代）**：`data/metrics.jsonl` / `data/traces.jsonl` 结构化产物（当前保留 Arthas 原生日志 + CLI `--json` 状态；门户可继续解析原日志或调用 `--json`）、`programs.properties` 归属映射（当前无程序归类逻辑）、P95/P99 与 JVM 基线指标、中文批处理提示（`monitor.bat` 采用 ASCII 以防 Windows 代码页问题）。
