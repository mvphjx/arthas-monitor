# arthas-monitor 1.1.0（Java 8 单 jar，Linux / Windows）

按业务监听端口发现 JVM，动态附加 Arthas 3.7.1，按 watchpoints 下发方法级性能监控（`monitor/trace/watch/stack`）。
**按需执行的检测工具**：无常驻进程、不注册服务；附加后后台任务由目标 JVM 内的 Arthas 托管并持续写日志。业务 JVM 重启/发版后重新执行一次 `start` 即可。

> **发布与部署**：发布包放在 [GitHub Releases](https://github.com/mvphjx/arthas-monitor/releases)（不进 Git 仓库）；如何打包发布、下载校验、Linux/Windows 部署与升级回滚见 [DEPLOY.md](DEPLOY.md)。

## 1. 环境要求

- 控制器：Java 8+（单 jar，零第三方依赖；随包 `lib/arthas/` 内置 Arthas 3.7.1 离线文件）。
- 目标 JVM：JDK8（生产统一版本）；**需要完整 JDK**（JDK 自带 `lib/tools.jar`，仅 JRE 无法 attach）。
- 权限：
  - Linux：与目标 JVM 同用户执行；root 执行时按 `monitor.runAs` 自动 `su -` 切换到目标属主；
  - Windows：与目标 JVM 同用户，或管理员权限；端口发现用 `netstat -ano`，JDK 定位用 PowerShell/WMIC。
- 路径建议不含空格；Arthas 监听地址与登录认证由 `arthas.ip` / `arthas.username` / `arthas.password` 控制（默认配置为 `0.0.0.0` + `admin`，暴露到网络时请务必改密码并限制访问）。

## 2. 目录

```
arthas-monitor/
├── bin/monitor.sh | monitor.bat
├── lib/arthas-monitor.jar        控制器（Java 8）
├── lib/arthas/                   Arthas 3.7.1 离线包
├── conf/monitor.properties       主配置
├── profiles/<目标>.watchpoints   监控点 + 顶部 #@ 目标元数据（端口/启用，开发维护）
├── logs/<目标>-perf.log          采集结果（Arthas 原生输出，持续追加）
├── logs/archive/                 超阈值轮转的 gzip 归档
└── run/<目标>.attach.log|.commands.txt   会话排障
```

## 3. 快速开始

```bash
# Linux
cd /path/to/arthas-monitor
./bin/monitor.sh discover            # 按业务端口发现 PID / JDK / 附加状态
./bin/monitor.sh doctor              # 自检（JDK tools.jar、权限、端口冲突、watchpoints）
./bin/monitor.sh start               # 附加全部目标并下发后台任务（幂等）
./bin/monitor.sh status              # 查看 PID / 附加状态 / 日志
tail -f logs/web-perf.log
./bin/monitor.sh stop                # 卸载 agent、清理后台任务
```

```bat
rem Windows
cd \path\to\arthas-monitor
bin\monitor.bat discover
bin\monitor.bat doctor
bin\monitor.bat start
bin\monitor.bat status
bin\monitor.bat stop
```

其它命令：

```bash
./bin/monitor.sh restart [目标...]      # stop 等端口释放后再 start
./bin/monitor.sh validate [目标...]     # 仅校验 watchpoints 语法
./bin/monitor.sh capture 7950 com.xxx.Foo bar 300 1 20   # 实时抓慢调用调用树（阈值ms 次数 超时s）
./bin/monitor.sh once web                # 前台单次抓该目标第一个 trace 监控点
./bin/monitor.sh import-legacy /old/conf/monitor.conf    # 导入旧配置与 watchpoints
./bin/monitor.sh <cmd> --json            # 单一 JSON 输出（给门户/脚本）
```

目标可写业务端口或名称（如 `7940` / `jboss`），省略表示全部。退出码：`0` 成功；`1` 失败；`2` status 部分附加。

### 目标发现与 profiles 元数据（v1.1.0+）

默认 `monitor.targets=auto`：扫描 `profiles/*.watchpoints`，**每个文件即一个目标**（文件名 = 目标名）。目标的行为由文件顶部的 `#@` 元数据指令声明：

```
#@port=7940         # 业务使用端口（用于按监听端口发现 JVM，必填）
#@telnetPort=3659   # Arthas telnet 监听端口
#@httpPort=8540     # Arthas HTTP 控制台端口
#@enabled=true      # 是否启用；false 时跳过该目标，status 标注“已禁用”
```

- **新增监控服务**：新建 `profiles/<服务名>.watchpoints`，顶部写上 `#@port=<业务端口>` 等即可（按需 `#@telnetPort` / `#@httpPort`；不写则从默认起点自动分配），然后 `validate` / `doctor` / `start`，无需改 `conf/monitor.properties`。
- **临时停用某目标**：把该文件 `#@enabled=false`；`start/stop/restart/capture/once` 会拒绝执行并提示，`validate/doctor/status` 仍可查看（doctor 仅做 watchpoints 校验）。
- **优先级**：`monitor.targets` 与 `target.<名称>.arthas.telnetPort/httpPort` 显式项 > profile 元数据 > 自动分配。若在 `monitor.targets` 只写名称（如 `jboss web`），端口全部取自对应 profile。
- 端口冲突校验（Arthas 端口彼此、与业务端口、JDWP 7949/7959/8787）仅对启用目标执行；`status --json` 目标项新增 `enabled` 字段，顶层新增 `disabled` 数量。

### Web 控制台访问

多个目标时各目标的 Arthas HTTP 端口不同（由 profile 元数据 `#@httpPort` 或 `target.<名称>.arthas.httpPort` 分配）。**Arthas 3.7.1 控制台前端默认连接 8563 端口**（代码中硬编码，忽略地址栏里的端口），直接打开 `http://主机:8564/` 时页面实际连的是 `主机:8563` 上的目标，会看到错误 PID。必须显式带 `?port=` 查询参数：

- web（httpPort=8550）：`http://<主机>:8550/?port=8550`
- jboss（httpPort=8540）：`http://<主机>:8540/?port=8540`
- ws（httpPort=8560）：`http://<主机>:8560/?port=8560`

启用 `arthas.username` / `arthas.password` 后，浏览器会弹出 Basic Auth 登录框（`401` + `WWW-Authenticate: Basic realm="arthas webconsole"`）；`status` 命令也会打印每个目标对应的控制台入口。

`./bin/monitor.sh status` 输出示例（三个目标均启用时；仓库默认 `ws` 为停用）：

```
arthas-monitor 1.1.0  运行状态（按需执行，不常驻）
主机: 192.168.131.23    目录: /HSHT/Service/arthas-monitor    Web 认证: admin（Basic Auth）    已附加: 3/3

目标   PID      业务端口  Arthas端口(telnet/http)  状态
-----  -------  --------  ----------------------  ------
jboss  1882997  7940      3659 / 8540             已附加
web    2083116  7950      3658 / 8550             已附加
ws     867162   7960      3660 / 8560             已附加

Web 控制台入口（Arthas 3.7.1 必须带 ?port=，否则前端默认连接 8563）
  jboss  http://192.168.131.23:8540/?port=8540
  web    http://192.168.131.23:8550/?port=8550
  ws     http://192.168.131.23:8560/?port=8560

日志
  jboss  logs/jboss-perf.log  292.6K  最后写入 12-16 15:20:38
  web    logs/web-perf.log    299.2K  最后写入 12-16 15:18:16
  ws     logs/ws-perf.log     114.7K  最后写入 12-16 15:20:57

提示: 已附加 3/3；业务 JVM 重启/发版后需重新执行 start 或 restart。
```

## 4. 配置（`conf/monitor.properties`）

| 配置 | 默认 | 说明 |
|---|---|---|
| `monitor.targets` | `auto` | `auto` 或留空：自动扫描 `profiles/*.watchpoints`（文件名=目标名）；也可显式写 `业务端口:名称[:profile]` 或只写名称（端口取自 profile 元数据）；显式项优先于元数据 |
| `target.<名称>.arthas.telnetPort` / `.httpPort` | profile 元数据 | 可选覆盖 `#@telnetPort` / `#@httpPort`；都没有时从 3658/8563 起自动选择未占用端口并校验冲突（仅启用目标） |
| `monitor.interval` | 30 | monitor 默认统计周期（秒）；watchpoint 第 4 段可写 `-c 120` 覆盖 |
| `monitor.excludeClassPattern` | `*EnhancerBySpringCGLIB*` | 排除 Spring 代理，避免重复统计 |
| `monitor.backgroundLimit` | 1000 | 后台 trace/watch/stack 最大捕获次数（`-n`） |
| `monitor.jobTimeout` | `3d` | 后台任务存活时长（`options job-timeout`） |
| `monitor.onceLimit` | 30 | once 抓取条数 |
| `monitor.waitSeconds` | 90 | start 等待 telnet 端口就绪的超时 |
| `monitor.runAs` | - | Linux root 执行时切换到的目标 JVM 属主；Windows 忽略 |
| `monitor.javaHome` | 自动 | 显式指定附着用 JDK；默认优先用目标进程自身的 java（`/proc/<pid>/exe` 或 Windows 进程路径） |
| `monitor.webHost` | 自动探测 | 可选：`status` 输出的 Web 控制台 URL 使用的主机名/IP（多网卡探测不准时显式指定） |
| `monitor.log.*` | 30MB / 3000行 / 3份 | 日志超阈值时在未附加/停止状态下轮转 gzip 归档 |

### Arthas 监听与认证

| 配置 | 默认 | 说明 |
|---|---|---|
| `arthas.ip` | `127.0.0.1` | 附加时通过 `--target-ip` 下发；`0.0.0.0` 表示所有网卡可访问 Arthas |
| `arthas.username` | 空 | 附加时通过 `--username` 下发，启用 Arthas 登录认证 |
| `arthas.password` | 空 | 附加时通过 `--password` 下发；非空时建议同时配置用户名 |

> 兼容 `monitor.arthas.ip` / `monitor.arthas.username` / `monitor.arthas.password` 别名；`arthas.localConnectionNonAuth=true`（Arthas 默认）时本机 127.0.0.1 连接免认证，远程连接需账号密码。

兼容旧配置：`import-legacy <旧monitor.conf>` 会生成 `conf/monitor.properties` 并把同目录 `*.watchpoints` 复制到 `profiles/`。

## 5. Watchpoints（由开发人员维护）

`profiles/<profile>.watchpoints`：顶部用 `#@port=` / `#@telnetPort=` / `#@httpPort=` / `#@enabled=` 元数据声明目标信息（见上节）。仓库默认 `jboss`（7940）/ `web`（7950）启用，各含登录与通用检索两组核心监控点（4 条）；`ws`（7960）设 `#@enabled=false` 默认停用（保留 4 条，改为 `true` 即启用）。监控点每行格式：

```
类型|类全限定名|方法名|条件/表达式|说明
```

- `monitor`：周期统计（total/success/fail/avg-rt/fail-rate）；第 4 段为空用 `monitor.interval`，非空则作为额外参数（如 `-c 60`）。
- `trace`：耗时满足条件时打印逐层调用树（如 `#cost>300`），按 `-n backgroundLimit` 限定次数。
- `watch`：打印入参/返回/异常（`-x 2`）。
- `stack`：打印调用栈。

工具在 `start` 时用 `sc` 逐类预检并输出「监控点类 X/Y 已加载」，未加载类会点名告警（Arthas 只能增强 attach 时已加载的类；先跑一次业务让类加载后再 `restart`）。

## 6. 设计边界

- **无常驻/无守护/无服务托管**：工具调用结束即退出；监控数据由目标 JVM 内 Arthas 后台任务写入 `logs/`。业务 JVM 重启后需重新执行 `start`（可由门户一键触发或外部调度器定时调用幂等 `start`）。
- **核心与门户解耦**：核心只提供 CLI 与 `--json`；门户是可选 UI，读取 `logs/*-perf.log` 或调用 CLI 即可。
- **监控点内容由开发维护**：工具只做格式校验、类加载预检与命令下发，不内置模板/不自动探点。
- **幂等**：telnet 端口已监听则 `start` 跳过；同一 PID 被多个业务端口映射时只在首次附加（如需多目标不同 watchpoints 请避免共享同一 PID）。
- **日志轮转时机**：仅在未附加/停止时（`start` 前或 `stop` 后）检查执行，避免 Arthas 运行中持有文件句柄问题。

## 7. 与旧版 `/HSHT/Service/monitoring` 的对应

| 旧版 | 本包 |
|---|---|
| `monitor.sh start/stop/restart/status/discover/once/capture` | 同名子命令 + `doctor/validate/import-legacy/--json` |
| `conf/monitor.conf` + `ENABLED_TARGETS`/`MONITOR_TARGETS` | `conf/monitor.properties`（可 `import-legacy` 转换） |
| `conf/<目标>.watchpoints` | `profiles/<目标>.watchpoints`（自动兼容查找 `conf/`） |
| `logs/<目标>-perf.log` 原生日志格式 | 保持不变 |
| 门户 `hsht_monitor_ctl.sh` 幂等/等待逻辑 | 已内置到 `start/stop` |
