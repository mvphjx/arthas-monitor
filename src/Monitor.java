import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import java.util.zip.GZIPOutputStream;

/**
 * arthas-monitor 核心工具（Java 8，单 jar，零第三方依赖）
 * 按需执行：discover / doctor / start / stop / restart / status / capture / once / validate / import-legacy
 */
public class Monitor {
    static final String VERSION = "1.1.0";
    static final boolean WIN = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    static File HOME;
    static Config CFG;
    static boolean JSON_OUT = false;
    static PrintStream OUT = System.out;
    static PrintStream ERR = System.err;

    public static void main(String[] args) {
        try {
            OUT = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
            ERR = new PrintStream(new FileOutputStream(FileDescriptor.err), true, "UTF-8");
        } catch (Exception ignore) {}
        int rc;
        try {
            rc = run(args);
        } catch (MException e) {
            emitError(e.getMessage(), e.json);
            rc = e.code;
        } catch (Throwable t) {
            emitError("内部错误: " + t.getClass().getSimpleName() + ": " + t.getMessage(), false);
            if (!JSON_OUT) t.printStackTrace(ERR);
            rc = 1;
        }
        OUT.flush();
        ERR.flush();
        System.exit(rc);
    }

    static void emitError(String msg, boolean asJson) {
        if (asJson || JSON_OUT) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ok", Boolean.FALSE);
            m.put("error", msg);
            OUT.println(toJson(m));
        } else {
            ERR.println("[ERROR] " + msg);
        }
    }

    static int run(String[] argv) throws Exception {
        List<String> pos = new ArrayList<String>();
        for (String a : argv) {
            if ("--json".equals(a)) JSON_OUT = true;
            else if ("-h".equals(a) || "-help".equals(a) || "--help".equals(a)) pos.add("help");
            else if ("-v".equals(a) || "--version".equals(a)) pos.add("version");
            else pos.add(a);
        }
        if (pos.isEmpty()) pos.add("help");
        String cmd = pos.remove(0).toLowerCase(Locale.ROOT);
        if ("help".equals(cmd) || "version".equals(cmd)) {
            if ("version".equals(cmd)) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("name", "arthas-monitor");
                m.put("version", VERSION);
                m.put("os", System.getProperty("os.name", ""));
                if (JSON_OUT) OUT.println(toJson(m)); else OUT.println("arthas-monitor " + VERSION);
                return 0;
            }
            usage();
            return 0;
        }
        HOME = resolveHome();
        if ("import-legacy".equals(cmd)) {
            return cmdImportLegacy(pos);
        }
        File conf = new File(HOME, "conf/monitor.properties");
        if (!conf.isFile()) {
            throw new MException("找不到配置文件: " + conf + " （可从旧版导入: monitor import-legacy <旧monitor.conf路径>）", 1, JSON_OUT);
        }
        CFG = Config.load(conf);

        // 非 Windows：root 执行时按 runAs 切换到目标 JVM 属主（与旧脚本一致，避免 .arthas/日志属主为 root）
        if (maybeReexecAsRunAs(argv)) return -2; // unreachable when reexec succeeded

        switch (cmd) {
            case "discover": return cmdDiscover(pos);
            case "doctor": return cmdDoctor(pos);
            case "validate": return cmdValidate(pos);
            case "start": return cmdStart(pos);
            case "stop": return cmdStop(pos);
            case "restart": return cmdRestart(pos);
            case "status": return cmdStatus(pos);
            case "capture": return cmdCapture(pos);
            case "once": return cmdOnce(pos);
            default:
                throw new MException("未知命令: " + cmd + "（可用: discover doctor validate start stop restart status capture once import-legacy help）", 1, JSON_OUT);
        }
    }

    static void usage() {
        OUT.println("arthas-monitor " + VERSION + " — Arthas 方法级性能监控（按业务端口发现 JVM，按需执行，无守护进程）");
        OUT.println();
        OUT.println("用法: monitor <命令> [目标...] [--json]");
        OUT.println();
        OUT.println("命令:");
        OUT.println("  discover [目标...]                 按业务端口发现 JVM PID / JDK / 附加状态");
        OUT.println("  doctor   [目标...]                 环境与配置自检（完整 JDK8、权限、端口、watchpoints）");
        OUT.println("  validate [目标...]                校验 watchpoints 语法");
        OUT.println("  start    [目标...]                 附加 Arthas 并下发 watchpoints 后台任务（幂等）");
        OUT.println("  stop     [目标...]                 停止监控（卸载 agent，清除后台任务）");
        OUT.println("  restart  [目标...]                 stop + start");
        OUT.println("  status   [目标...]                 查看 PID / 附加状态 / 日志");
        OUT.println("  capture  <目标> <类> <方法> [阈值ms] [次数] [超时秒]   实时抓一次慢调用调用树");
        OUT.println("  once     <目标>                    前台单次抓该目标第一个 trace 监控点");
        OUT.println("  import-legacy <旧monitor.conf>     将旧版 monitor.conf/watchpoints 导入本包");
        OUT.println("  help | version");
        OUT.println();
        OUT.println("目标: 业务端口或名称（如 7940 / jboss）；省略表示全部。--json 输出单一 JSON。");
        OUT.println("目标元数据: 默认读取 profiles/*.watchpoints 顶部的 #@port / #@telnetPort / #@httpPort / #@enabled（monitor.targets=auto 自动发现）。");
    }

    // ==================== 命令实现 ====================

    static int cmdValidate(List<String> pos) throws Exception {
        List<Target> ts = selectTargets(pos, true);
        List<Map<String, Object>> arr = new ArrayList<Map<String, Object>>();
        boolean ok = true;
        for (Target t : ts) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", t.name);
            m.put("port", t.port);
            m.put("watchpoints", t.wpFile.getAbsolutePath());
            List<String> errs = new ArrayList<String>();
            List<String> warns = new ArrayList<String>();
            List<WP> wps = loadWatchpoints(t, errs, warns);
            warns.addAll(t.metaWarnings);
            m.put("ok", errs.isEmpty());
            m.put("enabled", t.enabled);
            m.put("entries", wps.size());
            m.put("errors", errs);
            m.put("warnings", warns);
            if (!errs.isEmpty()) ok = false;
            arr.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", ok);
        out.put("version", VERSION);
        out.put("targets", arr);
        if (JSON_OUT) OUT.println(toJson(out));
        else {
            for (Map<String, Object> m : arr) {
                OUT.println((Boolean.TRUE.equals(m.get("ok")) ? "[OK]   " : "[FAIL] ") + m.get("name") + " (" + m.get("port") + ")"
                        + (Boolean.TRUE.equals(m.get("enabled")) ? "" : "（已禁用）")
                        + " watchpoints=" + m.get("watchpoints") + " entries=" + m.get("entries"));
                for (Object e : (List<?>) m.get("errors")) OUT.println("   ERROR: " + e);
                for (Object w : (List<?>) m.get("warnings")) OUT.println("   WARN : " + w);
            }
        }
        return ok ? 0 : 1;
    }

    static int cmdDiscover(List<String> pos) throws Exception {
        List<Target> ts = selectTargets(pos);
        List<Map<String, Object>> arr = new ArrayList<Map<String, Object>>();
        for (Target t : ts) arr.add(inspect(t).toMap(false));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", true);
        out.put("version", VERSION);
        out.put("versionLabel", "arthas-monitor " + VERSION);
        out.put("targets", arr);
        if (JSON_OUT) OUT.println(toJson(out));
        else {
            OUT.println("[INFO] 按业务端口发现目标进程:");
            for (Map<String, Object> m : arr) {
                boolean alive = Boolean.TRUE.equals(m.get("processAlive"));
                if (alive) {
                    OUT.println(String.format("  %-8s 端口=%-5s PID=%-8s attached=%s telnet=%s http=%s java=%s",
                            m.get("name"), m.get("port"), m.get("pid"), m.get("attached"),
                            m.get("telnetPort"), m.get("httpPort"), m.get("javaBin")));
                } else {
                    OUT.println(String.format("  %-8s 端口=%-5s 未发现监听 JVM", m.get("name"), m.get("port")));
                }
            }
        }
        return 0;
    }

    static int cmdDoctor(List<String> pos) throws Exception {
        List<Target> ts = selectTargets(pos, true);
        List<Map<String, Object>> arr = new ArrayList<Map<String, Object>>();
        boolean anyError = false;
        for (Target t : ts) {
            List<String> werrs = new ArrayList<String>();
            List<String> warns = new ArrayList<String>();
            List<WP> wps = loadWatchpoints(t, werrs, warns);
            warns.addAll(t.metaWarnings);
            if (!t.enabled) {
                List<Map<String, Object>> issues = new ArrayList<Map<String, Object>>();
                addIssue(issues, "info", "watchpoints=" + t.wpFile.getAbsolutePath());
                for (String e : werrs) addIssue(issues, "error", "watchpoints: " + e);
                for (String w : warns) addIssue(issues, "warn", "watchpoints: " + w);
                addIssue(issues, "info", "watchpoints 条目数=" + wps.size());
                addIssue(issues, "info", "目标已禁用（#@enabled=false），跳过运行时检查");
                boolean hasErr = !werrs.isEmpty();
                if (hasErr) anyError = true;
                TargetState dst = new TargetState();
                dst.target = t;
                dst.jdk = null;
                Map<String, Object> m = dst.toMap(true);
                m.put("issues", issues);
                m.put("ok", !hasErr);
                arr.add(m);
                continue;
            }
            TargetState st = inspect(t);
            List<Map<String, Object>> issues = new ArrayList<Map<String, Object>>();
            addIssue(issues, "info", "watchpoints=" + t.wpFile.getAbsolutePath());
            for (String e : werrs) addIssue(issues, "error", "watchpoints: " + e);
            for (String w : warns) addIssue(issues, "warn", "watchpoints: " + w);
            addIssue(issues, "info", "watchpoints 条目数=" + wps.size());

            if (st.pid <= 0) {
                addIssue(issues, "error", "业务端口 " + t.port + " 未发现监听进程");
            } else if (!st.processAlive) {
                addIssue(issues, "error", "业务端口 " + t.port + " 对应 PID " + st.pid + " 不存在");
            } else {
                if (!st.isJava) addIssue(issues, "error", "PID " + st.pid + " 看起来不是 Java 进程（exe=" + nullToEmpty(st.exePath) + "）");
                if (st.disableAttach) addIssue(issues, "error", "目标 JVM 启用了 -XX:+DisableAttachMechanism，无法动态附加");
                if (st.jdk.toolsOk) {
                    addIssue(issues, "info", "JDK=" + st.jdk.javaHome + "（完整 JDK，tools.jar 存在，来源 " + st.jdk.source + "）");
                } else {
                    addIssue(issues, "error", "未找到完整 JDK8 / tools.jar：" + st.jdk.error + "（JDK8 attach 需要 JDK 自带 lib/tools.jar，仅 JRE 不行；可配置 monitor.javaHome）");
                }
                if (!None(st.exePath) && st.jdk.javaHome != null && st.jdk.source.startsWith("target")) {
                    addIssue(issues, "info", "已优先采用目标进程自身 JDK：" + st.jdk.javaHome);
                }
                // Linux 权限
                if (!WIN) {
                    String user = System.getProperty("user.name", "");
                    String owner = procOwner(st.pid);
                    addIssue(issues, "info", "当前用户=" + user + "，目标进程属主=" + owner + (None(CFG.runAs) ? "" : "，配置 runAs=" + CFG.runAs));
                    if (owner != null && !"root".equals(user) && !owner.equals(user)) {
                        addIssue(issues, "error", "当前用户 " + user + " 与目标进程属主 " + owner + " 不同，且非 root，无法 attach");
                    }
                }
            }
            // 端口冲突
            if (t.telnetPort == t.httpPort) addIssue(issues, "error", "Arthas telnet 与 http 端口相同: " + t.telnetPort);
            if (t.telnetPort == t.port || t.httpPort == t.port) addIssue(issues, "error", "Arthas 端口与业务端口冲突");
            for (Target o : CFG.targets) {
                if (o == t || !o.enabled) continue;
                if (o.port == t.telnetPort || o.port == t.httpPort || o.telnetPort == t.telnetPort || o.httpPort == t.httpPort || o.telnetPort == t.httpPort || o.httpPort == t.telnetPort) {
                    if (o.telnetPort == t.telnetPort || o.httpPort == t.httpPort || o.telnetPort == t.httpPort || o.httpPort == t.telnetPort)
                        addIssue(issues, "error", "Arthas 端口与目标 " + o.name + " 冲突");
                }
            }
            if (!PortUtil.isListening("127.0.0.1", t.telnetPort)) {
                addIssue(issues, "info", "Arthas telnet 端口 " + t.telnetPort + " 当前未监听（未附加）");
            } else {
                addIssue(issues, "info", "Arthas telnet 端口 " + t.telnetPort + " 已监听（已附加）");
            }
            // 是否错误
            boolean hasErr = false;
            for (Map<String, Object> i : issues) if ("error".equals(i.get("level"))) hasErr = true;
            if (hasErr) anyError = true;
            Map<String, Object> m = st.toMap(true);
            m.put("issues", issues);
            m.put("ok", !hasErr);
            arr.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", !anyError);
        out.put("version", VERSION);
        out.put("home", HOME.getAbsolutePath());
        out.put("os", System.getProperty("os.name", "") + " " + System.getProperty("os.arch", ""));
        out.put("controllerJava", System.getProperty("java.home", "") + " " + System.getProperty("java.version", ""));
        out.put("targets", arr);
        if (JSON_OUT) OUT.println(toJson(out));
        else {
            OUT.println("[INFO] home=" + HOME + "  os=" + System.getProperty("os.name") + "  java=" + System.getProperty("java.version"));
            for (Map<String, Object> m : arr) {
                OUT.println("--- " + m.get("name") + " (端口 " + m.get("port") + ") --- " + (Boolean.TRUE.equals(m.get("ok")) ? "OK" : "存在问题")
                        + (Boolean.TRUE.equals(m.get("enabled")) ? "" : "（已禁用）"));
                for (Object io : (List<?>) m.get("issues")) {
                    @SuppressWarnings("unchecked") Map<String, Object> im = (Map<String, Object>) io;
                    String lv = String.valueOf(im.get("level")).toUpperCase(Locale.ROOT);
                    OUT.println("  [" + lv + "] " + im.get("message"));
                }
            }
        }
        return anyError ? 1 : 0;
    }

    static int cmdStart(List<String> pos) throws Exception {
        List<Target> ts = selectTargets(pos);
        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
        boolean failed = false, partial = false;
        Map<Integer, String> startedPids = new HashMap<Integer, String>();
        for (Target t : ts) {
            TargetState st = inspect(t);
            Map<String, Object> res = baseResult(t, st);
            if (st.pid > 0 && st.processAlive && startedPids.containsKey(st.pid)) {
                res.put("ok", true);
                res.put("attached", true);
                res.put("skipped", true);
                res.put("message", "PID " + st.pid + " 已由目标 " + startedPids.get(st.pid) + " 附加，跳过以避免重复增强");
                results.add(res);
                continue;
            }
            if (st.pid <= 0 || !st.processAlive) {
                res.put("ok", false);
                res.put("error", "业务端口 " + t.port + " 未发现监听 JVM");
                failed = true;
                results.add(res);
                continue;
            }
            if (!st.isJava) {
                res.put("ok", false);
                res.put("error", "PID " + st.pid + " 不是 Java 进程");
                failed = true;
                results.add(res);
                continue;
            }
            if (PortUtil.isListening("127.0.0.1", t.telnetPort)) {
                // 幂等：已附加则跳过
                res.put("ok", true);
                res.put("attached", true);
                res.put("skipped", true);
                res.put("message", "检测到 Arthas telnet " + t.telnetPort + " 已监听，判定已附加，跳过（需要重挂请用 restart）");
                startedPids.put(st.pid, t.name);
                results.add(res);
                continue;
            }
            if (!st.jdk.toolsOk) {
                res.put("ok", false);
                res.put("error", "未找到完整 JDK8(tools.jar): " + st.jdk.error);
                failed = true;
                results.add(res);
                continue;
            }
            try {
                List<String> werrs = new ArrayList<String>();
                List<String> warns = new ArrayList<String>();
                List<WP> wps = loadWatchpoints(t, werrs, warns);
                if (!werrs.isEmpty()) {
                    throw new MException("watchpoints 校验失败: " + werrs.get(0), 1, JSON_OUT);
                }
                try { rotateIfNeeded(t); } catch (Exception re) { res.put("rotateWarning", re.getMessage()); }
                AttachOutcome ao = attach(t, st, wps);
                res.put("ok", ao.ok);
                res.put("attached", ao.ready);
                res.put("tasks", ao.tasks);
                res.put("classesLoaded", ao.classesLoaded);
                res.put("classesTotal", ao.classesTotal);
                res.put("log", t.logFile.getAbsolutePath());
                if (!ao.ok) {
                    res.put("error", ao.error);
                    failed = true;
                } else if (!ao.ready) {
                    failed = true;
                } else {
                    startedPids.put(st.pid, t.name);
                }
            } catch (Exception e) {
                res.put("ok", false);
                res.put("error", e.getMessage());
                failed = true;
                // 异常路径也要在 attach.log 留痕（如找不到 arthas-boot、watchpoints 校验失败等）
                appendAttachError(t, "", e.getMessage());
            }
            results.add(res);
        }
        boolean allOk = !failed;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", allOk);
        out.put("version", VERSION);
        out.put("action", "start");
        out.put("targets", results);
        if (JSON_OUT) OUT.println(toJson(out));
        else {
            for (Map<String, Object> r : results) {
                if (Boolean.TRUE.equals(r.get("ok"))) {
                    if (Boolean.TRUE.equals(r.get("skipped"))) OUT.println("[INFO] [" + r.get("name") + ":" + r.get("port") + "] " + r.get("message"));
                    else {
                        OUT.println("[INFO] [" + r.get("name") + ":" + r.get("port") + "] 已附加 PID=" + r.get("pid") + "，任务数=" + r.get("tasks")
                                + "，监控点类 " + r.get("classesLoaded") + "/" + r.get("classesTotal") + " 已加载，日志=" + r.get("log"));
                        Object cl = r.get("classList");
                        if (cl instanceof List) {
                            for (Object o : (List<?>) cl) {
                                @SuppressWarnings("unchecked") Map<String, Object> cm = (Map<String, Object>) o;
                                if (!Boolean.TRUE.equals(cm.get("loaded"))) {
                                    OUT.println("[WARN] [" + r.get("name") + ":" + r.get("port") + "] 监控点类未加载，本次不生效: " + cm.get("class"));
                                }
                            }
                        }
                    }
                } else {
                    OUT.println("[ERROR] [" + r.get("name") + ":" + r.get("port") + "] " + r.get("error"));
                }
            }
            if (allOk) OUT.println("[INFO] 启动完成。用 status 查看状态，tail -f 日志观察耗时数据。");
        }
        return allOk ? 0 : 1;
    }

    static int cmdStop(List<String> pos) throws Exception {
        List<Target> ts = selectTargets(pos);
        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
        boolean failed = false;
        for (Target t : ts) {
            TargetState st = inspect(t);
            Map<String, Object> res = baseResult(t, st);
            if (st.pid <= 0 || !st.processAlive) {
                res.put("ok", true);
                res.put("attached", false);
                res.put("skipped", true);
                res.put("message", "业务端口 " + t.port + " 无进程，跳过");
                results.add(res);
                continue;
            }
            if (!PortUtil.isListening("127.0.0.1", t.telnetPort)) {
                res.put("ok", true);
                res.put("attached", false);
                res.put("skipped", true);
                res.put("message", "Arthas telnet " + t.telnetPort + " 未监听（未附加或已停止）");
                try { rotateIfNeeded(t); } catch (Exception ignored) {}
                results.add(res);
                continue;
            }
            if (!st.jdk.toolsOk) {
                res.put("ok", false);
                res.put("error", "未找到完整 JDK8(tools.jar): " + st.jdk.error);
                failed = true;
                results.add(res);
                continue;
            }
            try {
                ExecResult er = runArthasOnce(st.jdk, st.pid, t, "stop", 20);
                boolean released = waitPortState(t.telnetPort, false, Math.max(10, CFG.waitSeconds / 3));
                res.put("ok", released);
                res.put("attached", !released);
                res.put("exitCode", er.rc);
                res.put("output", er.out);
                if (!released) {
                    res.put("error", "stop 已执行但 telnet 端口 " + t.telnetPort + " 在等待时间内未释放");
                    failed = true;
                    appendAttachError(t, "", (String) res.get("error"));
                } else {
                    try { rotateIfNeeded(t); } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                res.put("ok", false);
                res.put("error", e.getMessage());
                failed = true;
                appendAttachError(t, "", e.getMessage());
            }
            results.add(res);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", !failed);
        out.put("version", VERSION);
        out.put("action", "stop");
        out.put("targets", results);
        if (JSON_OUT) OUT.println(toJson(out));
        else {
            for (Map<String, Object> r : results) {
                if (Boolean.TRUE.equals(r.get("ok"))) {
                    if (Boolean.TRUE.equals(r.get("skipped"))) OUT.println("[INFO] [" + r.get("name") + ":" + r.get("port") + "] " + r.get("message"));
                    else OUT.println("[INFO] [" + r.get("name") + ":" + r.get("port") + "] 已停止 Arthas（agent 已卸载、后台任务已清理）");
                } else {
                    OUT.println("[ERROR] [" + r.get("name") + ":" + r.get("port") + "] " + r.get("error"));
                }
            }
        }
        return failed ? 1 : 0;
    }

    static int cmdRestart(List<String> pos) throws Exception {
        final List<Target> ts = selectTargets(pos);
        List<String> names = new ArrayList<String>();
        for (Target t : ts) names.add(t.name);
        final boolean json = JSON_OUT;
        // 捕获子命令输出，避免 --json 时输出多段 JSON
        ByteArrayOutputStream stopBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream startBuf = new ByteArrayOutputStream();
        PrintStream oldOut = OUT;
        int stopRc, startRc;
        JSON_OUT = false;
        try {
            OUT = new PrintStream(stopBuf, true, "UTF-8");
            stopRc = cmdStop(names);
            OUT = new PrintStream(startBuf, true, "UTF-8");
            // 等待所有 telnet 端口释放后再 start
            for (Target t : ts) waitPortState(t.telnetPort, false, Math.max(10, CFG.waitSeconds / 3));
            startRc = cmdStart(names);
        } finally {
            OUT = oldOut;
            JSON_OUT = json;
        }
        String stopOut = decodeNative(stopBuf.toByteArray());
        String startOut = decodeNative(startBuf.toByteArray());
        boolean ok = stopRc == 0 && startRc == 0;
        if (JSON_OUT) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", ok);
            out.put("version", VERSION);
            out.put("action", "restart");
            out.put("stopExitCode", stopRc);
            out.put("startExitCode", startRc);
            out.put("stopOutput", stopOut);
            out.put("startOutput", startOut);
            OUT.println(toJson(out));
        } else {
            OUT.print(stopOut);
            OUT.print(startOut);
        }
        return ok ? 0 : 1;
    }

    static int cmdStatus(List<String> pos) throws Exception {
        List<Target> ts = selectTargets(pos, true);
        List<Map<String, Object>> arr = new ArrayList<Map<String, Object>>();
        String host = hostForUrl();
        int up = 0, exp = 0, disabled = 0;
        for (Target t : ts) {
            Map<String, Object> m;
            if (t.enabled) {
                TargetState st = inspect(t);
                m = st.toMap(false);
                if (st.processAlive) {
                    exp++;
                    if (st.attached) up++;
                }
                File lf = t.logFile;
                if (lf != null && lf.isFile()) {
                    m.put("logSizeBytes", lf.length());
                    m.put("logModified", new Date(lf.lastModified()).toString());
                    m.put("logModifiedMillis", lf.lastModified());
                    try { m.put("logRecent", recentStats(lf)); } catch (Exception ignored) {}
                }
            } else {
                disabled++;
                TargetState st = new TargetState();
                st.target = t;
                st.jdk = null;
                m = st.toMap(false);
            }
            m.put("enabled", t.enabled);
            if (t.httpPort > 0) {
                m.put("webConsolePath", "/?port=" + t.httpPort);
                m.put("webConsoleUrl", "http://" + host + ":" + t.httpPort + "/?port=" + t.httpPort);
            } else {
                m.put("webConsolePath", null);
                m.put("webConsoleUrl", null);
            }
            arr.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", exp > 0 && up == exp ? true : (up == 0 ? false : "partial"));
        out.put("version", VERSION);
        out.put("host", host);
        out.put("home", HOME.getAbsolutePath());
        out.put("authEnabled", !None(CFG.arthasUsername));
        out.put("authUser", None(CFG.arthasUsername) ? null : CFG.arthasUsername);
        out.put("attached", up);
        out.put("expected", exp);
        out.put("disabled", disabled);
        out.put("targets", arr);
        if (JSON_OUT) OUT.println(toJson(out));
        else {
            boolean auth = !None(CFG.arthasUsername);
            OUT.println("arthas-monitor " + VERSION + "  运行状态（按需执行，不常驻）");
            OUT.println("主机: " + host + "    目录: " + HOME.getAbsolutePath() + "    Web 认证: "
                    + (auth ? CFG.arthasUsername + "（Basic Auth）" : "未启用") + "    已附加: " + up + "/" + exp
                    + (disabled > 0 ? "    已禁用: " + disabled : ""));
            OUT.println();

            List<String[]> rows = new ArrayList<String[]>();
            rows.add(new String[]{"目标", "PID", "业务端口", "Arthas端口(telnet/http)", "状态"});
            for (Map<String, Object> m : arr) {
                boolean enabled = !Boolean.FALSE.equals(m.get("enabled"));
                boolean alive = Boolean.TRUE.equals(m.get("processAlive"));
                boolean attached = Boolean.TRUE.equals(m.get("attached"));
                String state = !enabled ? "已禁用" : (!alive ? "未运行" : (attached ? "已附加" : "未附加"));
                Object tp = m.get("telnetPort"), hp = m.get("httpPort");
                rows.add(new String[]{
                        String.valueOf(m.get("name")),
                        enabled && alive && m.get("pid") != null ? String.valueOf(m.get("pid")) : "-",
                        String.valueOf(m.get("port")),
                        (tp == null ? "-" : tp) + " / " + (hp == null ? "-" : hp),
                        state
                });
            }
            OUT.print(formatTable(rows));

            int nameW = 4;
            for (Map<String, Object> m : arr) nameW = Math.max(nameW, displayWidth(String.valueOf(m.get("name"))));

            if (arr.size() > disabled) {
                OUT.println();
                OUT.println("Web 控制台入口（Arthas 3.7.1 必须带 ?port=，否则前端默认连接 8563）");
                for (Map<String, Object> m : arr) {
                    if (Boolean.FALSE.equals(m.get("enabled"))) continue;
                    boolean alive = Boolean.TRUE.equals(m.get("processAlive"));
                    boolean attached = Boolean.TRUE.equals(m.get("attached"));
                    String suffix = !alive ? " （业务未运行）" : (attached ? "" : " （未附加，执行 start 后可用）");
                    OUT.println("  " + padRight(String.valueOf(m.get("name")), nameW) + "  " + m.get("webConsoleUrl") + suffix);
                }

                List<String[]> logRows = new ArrayList<String[]>();
                String homePrefix = HOME.getAbsolutePath();
                for (Map<String, Object> m : arr) {
                    if (Boolean.FALSE.equals(m.get("enabled"))) continue;
                    String rel = m.get("log") == null ? "" : String.valueOf(m.get("log"));
                    if (!None(rel) && rel.startsWith(homePrefix)) {
                        rel = rel.substring(homePrefix.length());
                        while (rel.startsWith(File.separator) || rel.startsWith("/") || rel.startsWith("\\")) rel = rel.substring(1);
                        rel = rel.replace('\\', '/');
                    }
                    String info;
                    if (m.get("logSizeBytes") != null) {
                        String tm = m.get("logModifiedMillis") != null
                                ? new SimpleDateFormat("MM-dd HH:mm:ss").format(new Date(((Number) m.get("logModifiedMillis")).longValue())) : "";
                        info = humanSize(((Number) m.get("logSizeBytes")).longValue()) + "  最后写入 " + tm;
                    } else {
                        info = Boolean.TRUE.equals(m.get("processAlive")) ? "尚未生成" : "-";
                    }
                    logRows.add(new String[]{String.valueOf(m.get("name")), rel, info});
                }
                if (!logRows.isEmpty()) {
                    OUT.println();
                    OUT.println("日志");
                    int laW = 4, lpW = 4;
                    for (String[] r : logRows) {
                        laW = Math.max(laW, displayWidth(r[0]));
                        lpW = Math.max(lpW, displayWidth(r[1]));
                    }
                    for (String[] r : logRows) {
                        OUT.println("  " + padRight(r[0], laW) + "  " + padRight(r[1], lpW) + "  " + r[2]);
                    }
                }
            }
            if (disabled > 0) {
                StringBuilder names = new StringBuilder();
                for (Target t : ts) {
                    if (t.enabled) continue;
                    if (names.length() > 0) names.append(", ");
                    names.append(t.name);
                }
                OUT.println();
                OUT.println("已禁用目标: " + names + "（profiles/<名称>.watchpoints #@enabled=false）");
            }
            OUT.println();
            if (exp == 0) OUT.println(disabled > 0
                    ? "提示: 没有启用且运行中的目标（已禁用 " + disabled + " 个）。"
                    : "提示: 未发现正在运行的目标（配置的业务端口无进程监听）。");
            else if (up < exp) OUT.println("提示: 已附加 " + up + "/" + exp + "，有目标未附加；执行 start 可附加。业务 JVM 重启/发版后需重新执行 start 或 restart。");
            else OUT.println("提示: 已附加 " + up + "/" + exp + "；业务 JVM 重启/发版后需重新执行 start 或 restart。");
        }
        if (exp == 0) return 1;
        if (up == exp) return 0;
        return 2;
    }

    static String formatTable(List<String[]> rows) {
        if (rows.isEmpty()) return "";
        int n = rows.get(0).length;
        int[] w = new int[n];
        for (String[] r : rows) for (int i = 0; i < n && i < r.length; i++) w[i] = Math.max(w[i], displayWidth(r[i]));
        StringBuilder sb = new StringBuilder();
        for (int ri = 0; ri < rows.size(); ri++) {
            String[] r = rows.get(ri);
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < n; i++) {
                if (i > 0) line.append("  ");
                String cell = i < r.length ? r[i] : "";
                if (i == n - 1) line.append(cell);
                else line.append(padRight(cell, w[i]));
            }
            sb.append(line.toString().replaceAll(" +$", "")).append('\n');
            if (ri == 0) {
                StringBuilder sep = new StringBuilder();
                for (int i = 0; i < n; i++) {
                    if (i > 0) sep.append("  ");
                    for (int k = 0; k < w[i]; k++) sep.append('-');
                }
                sb.append(sep).append('\n');
            }
        }
        return sb.toString();
    }

    static int displayWidth(String s) {
        if (s == null) return 0;
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x1100 && (c <= 0x115f || (c >= 0x2e80 && c <= 0xa4cf) || (c >= 0xac00 && c <= 0xd7a3)
                    || (c >= 0xf900 && c <= 0xfaff) || (c >= 0xfe30 && c <= 0xfe6f)
                    || (c >= 0xff00 && c <= 0xff60) || (c >= 0xffe0 && c <= 0xffe6))) w += 2;
            else w += 1;
        }
        return w;
    }

    static String padRight(String s, int width) {
        if (s == null) s = "";
        StringBuilder sb = new StringBuilder(s);
        for (int i = displayWidth(s); i < width; i++) sb.append(' ');
        return sb.toString();
    }

    static String hostForUrl() {
        if (CFG != null && !None(CFG.webHost)) return CFG.webHost.trim();
        if (CFG != null && !None(CFG.arthasIp)) {
            String ip = CFG.arthasIp.trim();
            if (!"0.0.0.0".equals(ip) && !"::".equals(ip) && !"127.0.0.1".equals(ip) && !"localhost".equalsIgnoreCase(ip)) return ip;
        }
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try { if (!ni.isUp() || ni.isLoopback()) continue; } catch (Exception e) { continue; }
                String nm = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.ROOT);
                if (nm.startsWith("docker") || nm.startsWith("veth") || nm.startsWith("virbr") || nm.startsWith("br-")
                        || nm.startsWith("tun") || nm.startsWith("tap") || nm.startsWith("lo")) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as != null && as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String h = a.getHostAddress();
                    if (!None(h) && !h.startsWith("127.")) return h;
                }
            }
        } catch (Throwable ignored) {}
        return "127.0.0.1";
    }

    static int cmdCapture(List<String> pos) throws Exception {
        if (pos.size() < 3) throw new MException("用法: monitor capture <目标> <类全限定名> <方法名> [阈值ms] [次数] [超时秒]", 1, JSON_OUT);
        String sel = pos.get(0), cls = pos.get(1), mth = pos.get(2);
        int cost = parseInt(pos.size() > 3 ? pos.get(3) : "0", 0, "阈值");
        int count = parseInt(pos.size() > 4 ? pos.get(4) : "1", 1, "次数");
        int to = parseInt(pos.size() > 5 ? pos.get(5) : "20", 20, "超时");
        if (cost < 0) throw new MException("阈值必须 >= 0", 1, JSON_OUT);
        count = Math.max(1, Math.min(20, count));
        to = Math.max(3, Math.min(60, to));
        if (!cls.matches("^[A-Za-z_][A-Za-z0-9_.$]*$")) throw new MException("类名含非法字符", 1, JSON_OUT);
        if (!mth.matches("^[A-Za-z_$<][A-Za-z0-9_$>]*$")) throw new MException("方法名含非法字符", 1, JSON_OUT);
        Target t = selectTarget(sel);
        TargetState st = inspect(t);
        if (st.pid <= 0 || !st.processAlive) throw new MException("[" + t.name + ":" + t.port + "] 进程不存在（业务端口无 JVM 监听）", 1, JSON_OUT);
        if (!st.jdk.toolsOk) throw new MException("未找到完整 JDK8(tools.jar): " + st.jdk.error, 1, JSON_OUT);
        StringBuilder cmd = new StringBuilder();
        cmd.append("trace ").append(cls).append(" ").append(mth).append(" '#cost>").append(cost).append("' -n ").append(count);
        if (!None(CFG.excludeClassPattern)) cmd.append(" --exclude-class-pattern '").append(CFG.excludeClassPattern).append("'");
        ExecResult er = runArthasOnceTimeout(st.jdk, st.pid, t, cmd.toString(), to * 1000L);
        boolean timedOut = er.timedOut;
        Map<String, Object> out = baseResult(t, st);
        out.put("ok", true);
        out.put("command", cmd.toString());
        out.put("thresholdMs", cost);
        out.put("count", count);
        out.put("timeoutSec", to);
        out.put("timedOut", timedOut);
        out.put("output", er.out);
        if (timedOut) out.put("message", "等待 " + to + "s 内没有命中满足条件的调用（可能业务空闲或阈值偏高）");
        if (JSON_OUT) OUT.println(toJson(out));
        else {
            OUT.println("[INFO] [" + t.name + ":" + t.port + "] 实时抓取: " + cmd + "（最多等待 " + to + "s）");
            OUT.print(er.out);
            if (timedOut) OUT.println("[WARN] 等待 " + to + "s 内没有命中满足条件的调用（可能业务空闲或阈值偏高）");
        }
        return 0;
    }

    static int cmdOnce(List<String> pos) throws Exception {
        Target t;
        if (pos.isEmpty() || "all".equalsIgnoreCase(pos.get(0))) {
            t = null;
            for (Target x : CFG.targets) if (x.enabled) { t = x; break; }
            if (t == null) throw new MException("没有启用的监控目标（检查 profiles/*.watchpoints 的 #@enabled）", 1, JSON_OUT);
        } else {
            t = selectTarget(pos.get(0));
        }
        TargetState st = inspect(t);
        if (st.pid <= 0 || !st.processAlive) throw new MException("[" + t.name + ":" + t.port + "] 进程不存在", 1, JSON_OUT);
        if (!st.jdk.toolsOk) throw new MException("未找到完整 JDK8(tools.jar): " + st.jdk.error, 1, JSON_OUT);
        List<String> errs = new ArrayList<String>(), warns = new ArrayList<String>();
        List<WP> wps = loadWatchpoints(t, errs, warns);
        WP traceWp = null;
        for (WP w : wps) if ("trace".equals(w.type)) { traceWp = w; break; }
        if (traceWp == null) throw new MException("[" + t.name + ":" + t.port + "] 监控点文件中没有 trace 条目", 1, JSON_OUT);
        String cmd = buildCommand(traceWp, CFG.interval, CFG.onceLimit);
        ExecResult er = runArthasOnce(st.jdk, st.pid, t, cmd, 60);
        Map<String, Object> out = baseResult(t, st);
        out.put("ok", true);
        out.put("command", cmd);
        out.put("output", er.out);
        if (JSON_OUT) OUT.println(toJson(out));
        else {
            OUT.println("[INFO] [" + t.name + ":" + t.port + "] 前台单次抓取: " + cmd + "（最多 " + CFG.onceLimit + " 次匹配调用）");
            OUT.print(er.out);
        }
        return 0;
    }

    static int cmdImportLegacy(List<String> pos) throws Exception {
        if (pos.isEmpty()) throw new MException("用法: monitor import-legacy <旧monitor.conf路径>", 1, JSON_OUT);
        File oldConf = new File(pos.get(0));
        if (!oldConf.isFile()) throw new MException("找不到旧配置文件: " + oldConf, 1, JSON_OUT);
        Properties lp = new Properties();
        try (Reader r = new InputStreamReader(new FileInputStream(oldConf), StandardCharsets.UTF_8)) { lp.load(r); }
        String rawTargets = unquote(lp.getProperty("MONITOR_TARGETS", ""));
        List<String[]> specs = new ArrayList<String[]>(); // port,name
        if (!None(rawTargets)) {
            for (String item : rawTargets.trim().split("[\\s,]+")) {
                if (None(item)) continue;
                String[] ps = item.split(":", -1);
                int port = parseInt(ps[0], 0, "端口");
                String name = ps.length > 1 && !None(ps[1]) ? ps[1] : defaultName(port);
                specs.add(new String[]{String.valueOf(port), name});
            }
        } else {
            String legacy = unquote(lp.getProperty("ENABLED_TARGETS", "web jboss ws"));
            for (String t : legacy.trim().split("[\\s,]+")) {
                if (None(t)) continue;
                int port; String name = t;
                if (t.matches("\\d+")) { port = Integer.parseInt(t); name = defaultName(port); }
                else if ("web".equals(t)) port = 7950;
                else if ("jboss".equals(t)) port = 7940;
                else if ("ws".equals(t)) port = 7960;
                else port = 0;
                if (port > 0) specs.add(new String[]{String.valueOf(port), name});
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# arthas-monitor 配置（由 import-legacy 从 ").append(oldConf.getAbsolutePath()).append(" 生成）\n");
        sb.append("# 目标：业务端口:名称[:profile]，空格分隔\n");
        sb.append("monitor.targets=");
        for (int i = 0; i < specs.size(); i++) { if (i > 0) sb.append(' '); sb.append(specs.get(i)[0]).append(':').append(specs.get(i)[1]); }
        sb.append("\n\n# Arthas 监听端口（每个目标不同；不写则由工具自动分配并校验冲突）\n");
        Map<String, String> metaLines = new HashMap<String, String>();
        for (String[] sp : specs) {
            String name = sp[1];
            String pre = name.toUpperCase(Locale.ROOT).replace('-', '_').replace('.', '_');
            String tp = unquote(lp.getProperty(pre + "_TELNET_PORT", ""));
            String hp = unquote(lp.getProperty(pre + "_HTTP_PORT", ""));
            if (!None(tp)) sb.append("target.").append(name).append(".arthas.telnetPort=").append(tp).append("\n");
            if (!None(hp)) sb.append("target.").append(name).append(".arthas.httpPort=").append(hp).append("\n");
            StringBuilder meta = new StringBuilder();
            meta.append("#@port=").append(sp[0]).append("\n");
            if (!None(tp)) meta.append("#@telnetPort=").append(tp).append("\n");
            if (!None(hp)) meta.append("#@httpPort=").append(hp).append("\n");
            meta.append("#@enabled=true\n");
            metaLines.put(name, meta.toString());
        }
        sb.append("\n# 采集参数\n");
        String v;
        if (!None(v = unquote(lp.getProperty("MONITOR_INTERVAL", "")))) sb.append("monitor.interval=").append(v).append("\n");
        if (!None(v = unquote(lp.getProperty("EXCLUDE_CLASS_PATTERN", "")))) sb.append("monitor.excludeClassPattern=").append(v).append("\n");
        if (!None(v = unquote(lp.getProperty("BACKGROUND_TASK_LIMIT", "")))) sb.append("monitor.backgroundLimit=").append(v).append("\n");
        if (!None(v = unquote(lp.getProperty("JOB_TIMEOUT", "")))) sb.append("monitor.jobTimeout=").append(v).append("\n");
        if (!None(v = unquote(lp.getProperty("ONCE_LIMIT", "")))) sb.append("monitor.onceLimit=").append(v).append("\n");
        if (!None(v = unquote(lp.getProperty("RUN_AS_USER", "")))) sb.append("monitor.runAs=").append(v).append("\n");
        File newConf = new File(HOME, "conf/monitor.properties");
        if (newConf.isFile()) {
            File bak = new File(HOME, "conf/monitor.properties.bak-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()));
            Files.copy(newConf.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        new File(HOME, "conf").mkdirs();
        writeUtf8(newConf, sb.toString());
        // 复制旧目录下的 watchpoints 到 profiles/
        File oldDir = oldConf.getParentFile();
        int copied = 0;
        if (oldDir != null && oldDir.isDirectory()) {
            File[] fs = oldDir.listFiles();
            if (fs != null) {
                File pdir = new File(HOME, "profiles"); pdir.mkdirs();
                for (File f : fs) {
                    if (f.isFile() && f.getName().endsWith(".watchpoints")) {
                        String base = f.getName().substring(0, f.getName().length() - ".watchpoints".length());
                        String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                        String meta = metaLines.get(base);
                        if (meta != null && !txt.contains("#@port=")) txt = meta + txt;
                        writeUtf8(new File(pdir, f.getName()), txt);
                        copied++;
                    }
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", true);
        out.put("config", newConf.getAbsolutePath());
        out.put("targets", specs.size());
        out.put("watchpointsCopied", copied);
        if (JSON_OUT) OUT.println(toJson(out));
        else OUT.println("[INFO] 已生成 " + newConf + "（目标 " + specs.size() + " 个，复制 watchpoints " + copied + " 个到 profiles/）");
        return 0;
    }

    // ==================== 核心流程 ====================

    static TargetState inspect(Target t) {
        TargetState st = new TargetState();
        st.target = t;
        st.pid = PortFinder.findPidByPort(t.port);
        if (st.pid > 0) {
            st.processAlive = Proc.alive(st.pid);
            ProcInfo pi = Proc.info(st.pid);
            st.exePath = pi.exePath;
            st.cmdline = pi.cmdline;
            st.isJava = Proc.isJava(pi);
            st.disableAttach = pi.cmdline != null && pi.cmdline.contains("-XX:+DisableAttachMechanism");
            st.jdk = Jdk.resolve(pi);
        } else {
            st.jdk = Jdk.resolve(null);
        }
        st.attached = PortUtil.isListening("127.0.0.1", t.telnetPort);
        return st;
    }

    /** 在 attach.log 末尾追加错误块：arthas 原始输出之外，把失败原因与诊断一并留存，避免日志看不到错误。 */
    static void appendAttachError(Target t, String sessionOut, String error) {
        try {
            File f = new File(HOME, "run/" + t.name + ".attach.log");
            String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
            StringBuilder sb = new StringBuilder();
            sb.append("\n===== ").append(stamp).append(" ERROR target=").append(t.name)
              .append(" port=").append(t.port).append(" =====\n");
            sb.append("[ERROR] ").append(error == null ? "执行失败（无具体原因）" : error).append('\n');
            String out = sessionOut == null ? "" : sessionOut;
            if (out.contains("Try to attach process") && !out.contains("wiki ") && !out.contains("Arthas Server")) {
                sb.append("[诊断] 附加进程卡在 \"Try to attach process\"：目标 JVM 可能长期无法到达安全点"
                        + "（频繁 Full GC 或 Metaspace 接近上限）。请检查该 JVM 的 GC / 内存状况，"
                        + "必要时重启该业务进程后再试。\n");
            }
            appendUtf8(f, sb.toString());
        } catch (Exception ignored) {}
    }

    static AttachOutcome attach(Target t, TargetState st, List<WP> wps) throws Exception {
        AttachOutcome o = new AttachOutcome();
        t.logFile.getParentFile().mkdirs();
        new File(HOME, "run").mkdirs();
        // 类清单（去重保序）
        List<String> classes = new ArrayList<String>();
        for (WP w : wps) if (!classes.contains(w.cls)) classes.add(w.cls);
        o.classesTotal = classes.size();
        // 日志 START 标记
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
        appendUtf8(t.logFile, "\n===== " + stamp + " START target=" + t.name + " port=" + t.port + " pid=" + st.pid + " tasks=" + wps.size() + " =====\n");
        // 交互式命令流
        List<String> cmds = new ArrayList<String>();
        cmds.add("options job-timeout " + CFG.jobTimeout);
        for (String c : classes) cmds.add("sc " + c);
        Map<String, String> cmdByWp = new LinkedHashMap<String, String>();
        for (WP w : wps) {
            String c = buildCommand(w, CFG.interval, CFG.backgroundLimit);
            c = c + " >> " + quoteRedir(t.logFile) + " &";
            cmdByWp.put(w.type + "|" + w.cls + "|" + w.mth + "|" + w.cond, c);
            cmds.add(c);
        }
        cmds.add("jobs");
        cmds.add("quit");
        writeUtf8(new File(HOME, "run/" + t.name + ".commands.txt"), joinLines(cmds));

        File boot = arthasBoot();
        if (!boot.isFile()) throw new MException("找不到 Arthas: " + boot, 1, JSON_OUT);
        List<String> args = new ArrayList<String>();
        args.add(st.jdk.javaBin);
        args.add("-Dfile.encoding=UTF-8");
        args.add("-jar");
        args.add(boot.getAbsolutePath());
        args.add("--telnet-port"); args.add(String.valueOf(t.telnetPort));
        args.add("--http-port"); args.add(String.valueOf(t.httpPort));
        addArthasBindArgs(args);
        args.add(String.valueOf(st.pid));
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.directory(boot.getParentFile());
        pb.redirectErrorStream(true);
        final Process p = pb.start();
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(new Runnable() { public void run() {
            byte[] b = new byte[8192]; int n;
            try { InputStream in = p.getInputStream(); while ((n = in.read(b)) > 0) { buf.write(b, 0, n); } } catch (Exception ignored) {}
        }});
        reader.start();
        OutputStream stdin = p.getOutputStream();
        try {
            sleep(3000);
            // 逐条发送：sc/options 后 1s，后台任务后 2s
            int idx = 0;
            sendLine(stdin, cmds.get(idx++)); // options
            sleep(1000);
            for (String c : classes) { sendLine(stdin, cmds.get(idx++)); sleep(1000); }
            int tasksSent = 0;
            for (String c : cmdByWp.values()) { sendLine(stdin, cmds.get(idx++)); sleep(2000); tasksSent++; }
            sendLine(stdin, cmds.get(idx++)); // jobs
            sleep(1000);
            sendLine(stdin, cmds.get(idx++)); // quit
            sleep(1000);
            o.tasks = tasksSent;
        } finally {
            try { stdin.close(); } catch (Exception ignored) {}
            boolean exited = p.waitFor(10, TimeUnit.SECONDS);
            if (!exited) p.destroyForcibly();
            try { reader.join(3000); } catch (Exception ignored) {}
        }
        String out = decodeNative(buf.toByteArray());
        writeUtf8(new File(HOME, "run/" + t.name + ".attach.log"), out);
        // 解析 sc 输出 Affect(row-cnt:N)，按 classes 顺序
        List<Integer> counts = new ArrayList<Integer>();
        Matcher m = Pattern.compile("row-cnt:(\\d+)").matcher(out);
        while (m.find()) counts.add(Integer.parseInt(m.group(1)));
        int loaded = 0;
        for (int i = 0; i < classes.size(); i++) {
            int cnt = i < counts.size() ? counts.get(i) : 0;
            boolean ok = cnt > 0;
            if (ok) loaded++;
            Map<String, Object> cm = new LinkedHashMap<String, Object>();
            cm.put("class", classes.get(i));
            cm.put("loaded", ok);
            cm.put("rowCnt", cnt);
            o.classList.add(cm);
        }
        o.classesLoaded = loaded;
        // 等待 telnet 端口就绪（attach 成功后 agent 常驻目标 JVM）
        o.ready = waitPortState(t.telnetPort, true, CFG.waitSeconds);
        if (!o.ready) {
            o.ok = false;
            o.error = "附加后 " + CFG.waitSeconds + "s 内 Arthas telnet 端口 " + t.telnetPort + " 未监听（请查看 " + new File(HOME, "run/" + t.name + ".attach.log") + "）";
            appendAttachError(t, out, o.error);
        } else o.ok = true;
        return o;
    }

    static String buildCommand(WP w, int interval, int limit) throws Exception {
        String c;
        String cond = w.cond == null ? "" : w.cond.trim();
        switch (w.type) {
            case "monitor":
                if (!cond.isEmpty()) c = "monitor " + cond + " " + w.cls + " " + w.mth;
                else c = "monitor -c " + interval + " " + w.cls + " " + w.mth;
                break;
            case "trace":
                if (!cond.isEmpty()) c = "trace " + w.cls + " " + w.mth + " '" + cond + "' -n " + limit;
                else c = "trace " + w.cls + " " + w.mth + " -n " + limit;
                break;
            case "watch":
                if (!cond.isEmpty()) c = "watch " + w.cls + " " + w.mth + " '" + cond + "' -x 2 -n " + limit;
                else c = "watch " + w.cls + " " + w.mth + " '{params,returnObj,throwExp}' -x 2 -n " + limit;
                break;
            case "stack":
                if (!cond.isEmpty()) c = "stack " + w.cls + " " + w.mth + " '" + cond + "' -n " + limit;
                else c = "stack " + w.cls + " " + w.mth + " -n " + limit;
                break;
            default: throw new MException("未知监控类型: " + w.type, 1, JSON_OUT);
        }
        if (!None(CFG.excludeClassPattern)) {
            c += " --exclude-class-pattern '" + CFG.excludeClassPattern + "'";
        }
        return c;
    }

    static void addArthasBindArgs(List<String> args) {
        args.add("--target-ip"); args.add(CFG.arthasIp);
        if (!None(CFG.arthasUsername)) { args.add("--username"); args.add(CFG.arthasUsername); }
        if (!None(CFG.arthasPassword)) { args.add("--password"); args.add(CFG.arthasPassword); }
    }

    static ExecResult runArthasOnce(Jdk jdk, int pid, Target t, String cmd, int timeoutSec) throws Exception {
        return runArthasOnceTimeout(jdk, pid, t, cmd, timeoutSec * 1000L);
    }

    static ExecResult runArthasOnceTimeout(Jdk jdk, int pid, Target t, String cmd, long timeoutMs) throws Exception {
        File boot = arthasBoot();
        if (!boot.isFile()) throw new MException("找不到 Arthas: " + boot, 1, JSON_OUT);
        List<String> args = new ArrayList<String>();
        args.add(jdk.javaBin);
        args.add("-Dfile.encoding=UTF-8");
        args.add("-jar");
        args.add(boot.getAbsolutePath());
        args.add("--telnet-port"); args.add(String.valueOf(t.telnetPort));
        args.add("--http-port"); args.add(String.valueOf(t.httpPort));
        addArthasBindArgs(args);
        args.add("-c"); args.add(cmd);
        args.add(String.valueOf(pid));
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.directory(boot.getParentFile());
        pb.redirectErrorStream(true);
        final Process p = pb.start();
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(new Runnable() { public void run() {
            byte[] b = new byte[8192]; int n;
            try { InputStream in = p.getInputStream(); while ((n = in.read(b)) > 0) buf.write(b, 0, n); } catch (Exception ignored) {}
        }});
        reader.start();
        boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        boolean timedOut = false;
        if (!done) { timedOut = true; p.destroy(); try { p.waitFor(2, TimeUnit.SECONDS); } catch (Exception ignored) {} p.destroyForcibly(); }
        try { reader.join(2000); } catch (Exception ignored) {}
        ExecResult r = new ExecResult();
        r.rc = done ? p.exitValue() : -1;
        r.timedOut = timedOut;
        r.out = stripAnsi(decodeNative(buf.toByteArray()));
        return r;
    }

    static String stripAnsi(String s) {
        if (s == null) return "";
        return s.replaceAll("\u001B\\[[0-9;]*[A-Za-z]", "").replace("\r\n", "\n").replace("\r", "\n");
    }

    static final class ExecResult { int rc; boolean timedOut; String out; }

    // ==================== 配置与目标 ====================

    static final class Config {
        List<Target> targets = new ArrayList<Target>();
        int interval = 30;
        int onceLimit = 30;
        int backgroundLimit = 1000;
        String jobTimeout = "3d";
        String excludeClassPattern = "*EnhancerBySpringCGLIB*";
        String runAs = "";
        String javaHome = "";
        String arthasIp = "127.0.0.1";
        String webHost = "";
        String arthasUsername = "";
        String arthasPassword = "";
        int waitSeconds = 90;
        long logMaxBytes = 30L * 1024 * 1024;
        int keepTailLines = 3000;
        int archiveKeep = 3;
        String profileDir = "profiles", logDir = "logs", runDir = "run";

        static Config load(File f) throws Exception {
            Properties p = new Properties();
            try (Reader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) { p.load(r); }
            Config c = new Config();
            c.interval = intProp(p, "monitor.interval", intProp(p, "MONITOR_INTERVAL", 30));
            c.onceLimit = intProp(p, "monitor.onceLimit", intProp(p, "ONCE_LIMIT", 30));
            c.backgroundLimit = intProp(p, "monitor.backgroundLimit", intProp(p, "BACKGROUND_TASK_LIMIT", 1000));
            c.jobTimeout = strProp(p, "monitor.jobTimeout", strProp(p, "JOB_TIMEOUT", "3d"));
            c.excludeClassPattern = strProp(p, "monitor.excludeClassPattern", strProp(p, "EXCLUDE_CLASS_PATTERN", "*EnhancerBySpringCGLIB*"));
            c.runAs = strProp(p, "monitor.runAs", strProp(p, "RUN_AS_USER", ""));
            c.javaHome = strProp(p, "monitor.javaHome", strProp(p, "JAVA_HOME", ""));
            c.arthasIp = strProp(p, "monitor.arthas.ip", strProp(p, "arthas.ip", "127.0.0.1"));
            c.webHost = strProp(p, "monitor.webHost", "");
            c.arthasUsername = strProp(p, "monitor.arthas.username", strProp(p, "arthas.username", ""));
            c.arthasPassword = strProp(p, "monitor.arthas.password", strProp(p, "arthas.password", ""));
            if (None(c.arthasIp)) c.arthasIp = "127.0.0.1";
            c.waitSeconds = intProp(p, "monitor.waitSeconds", 90);
            c.profileDir = strProp(p, "monitor.profileDir", "profiles");
            c.logDir = strProp(p, "monitor.logDir", "logs");
            c.runDir = strProp(p, "monitor.runDir", "run");
            c.logMaxBytes = parseSize(strProp(p, "monitor.log.maxBytes", "30MB"));
            c.keepTailLines = intProp(p, "monitor.log.keepTailLines", 3000);
            c.archiveKeep = intProp(p, "monitor.log.archiveKeep", 3);

            String raw = strProp(p, "monitor.targets", strProp(p, "MONITOR_TARGETS", ""));
            File pdir = new File(c.profileDir);
            if (!pdir.isAbsolute()) pdir = new File(HOME, c.profileDir);
            List<String> specs = new ArrayList<String>();
            boolean autoMode = false;
            if (None(raw) || "auto".equalsIgnoreCase(raw.trim()) || "*".equals(raw.trim())) {
                // 自动发现：扫描 profiles/*.watchpoints（文件名即目标名，顶部 #@ 元数据声明端口/启用）
                autoMode = true;
                File[] fs = pdir.listFiles();
                List<String> pnames = new ArrayList<String>();
                if (fs != null) {
                    for (File pf : fs) {
                        if (!pf.isFile() || !pf.getName().endsWith(".watchpoints")) continue;
                        String nm = pf.getName().substring(0, pf.getName().length() - ".watchpoints".length());
                        if (!nm.matches("[A-Za-z0-9_.-]+")) throw new MException("profiles 下监控点文件名非法: " + pf.getName() + "（名称仅字母数字 _ . -）", 1, JSON_OUT);
                        pnames.add(nm);
                    }
                }
                Collections.sort(pnames);
                for (String nm : pnames) specs.add("auto:" + nm);
                if (specs.isEmpty()) throw new MException("monitor.targets=auto，但 " + pdir + " 下没有 *.watchpoints 文件", 1, JSON_OUT);
            } else {
                for (String sp0 : raw.trim().split("[\\s,]+")) if (!None(sp0)) specs.add(sp0);
                if (specs.isEmpty()) throw new MException("monitor.targets 为空（可写 auto 自动发现 profiles/*.watchpoints）", 1, JSON_OUT);
            }
            Set<String> names = new HashSet<String>();
            List<Target> ts = new ArrayList<Target>();
            for (String sp : specs) {
                String name, profile, portStr = null;
                boolean auto = sp.startsWith("auto:");
                if (auto) {
                    name = sp.substring(5);
                    profile = name;
                } else {
                    String[] ps = sp.split(":", -1);
                    if (ps.length == 1 && !ps[0].matches("\\d+")) {
                        // 只写名称：业务端口等取自 profiles/<名称>.watchpoints 元数据
                        name = ps[0].trim();
                        profile = name;
                    } else {
                        if (!ps[0].matches("\\d+")) throw new MException("monitor.targets 格式错误: " + sp + "（应为 业务端口:名称[:profile]，或 profiles 中的文件名称）", 1, JSON_OUT);
                        portStr = ps[0].trim();
                        name = ps.length > 1 && !None(ps[1]) ? ps[1].trim() : defaultName(Integer.parseInt(portStr));
                        profile = ps.length > 2 && !None(ps[2]) ? ps[2].trim() : name;
                    }
                }
                if (None(name) || !name.matches("[A-Za-z0-9_.-]+")) throw new MException("目标名称含非法字符: " + name + "（仅字母数字 _ . -）", 1, JSON_OUT);
                if (!profile.matches("[A-Za-z0-9_.-]+")) throw new MException("profile 名称含非法字符: " + profile + "（仅字母数字 _ . -）", 1, JSON_OUT);
                if (!names.add(name)) throw new MException("目标名称重复: " + name, 1, JSON_OUT);
                File wp = resolve(new File(c.profileDir), profile + ".watchpoints");
                if (!wp.isFile()) {
                    File alt = new File(HOME, "conf/" + name + ".watchpoints");
                    if (alt.isFile()) wp = alt;
                }
                if (auto && !wp.isFile()) throw new MException("缺少监控点文件: profiles/" + profile + ".watchpoints", 1, JSON_OUT);
                ProfileMeta meta = wp.isFile() ? readProfileMeta(wp) : null;
                int port = -1;
                if (portStr != null) port = Integer.parseInt(portStr);
                else if (meta != null && meta.port > 0) port = meta.port;
                if (port <= 0) {
                    throw new MException("目标 " + name + " 未配置业务端口：请在 profiles/" + profile + ".watchpoints 顶部添加 #@port=<业务端口>，或在 monitor.targets 中显式写 业务端口:" + name, 1, JSON_OUT);
                }
                if (port > 65535) throw new MException("非法端口: " + port + "（目标 " + name + "）", 1, JSON_OUT);
                Target t = new Target();
                t.port = port; t.name = name; t.profile = profile;
                t.wpFile = wp;
                if (meta != null) {
                    t.telnetPort = meta.telnetPort;
                    t.httpPort = meta.httpPort;
                    t.enabled = meta.enabled;
                    t.metaWarnings = meta.warns;
                }
                ts.add(t);
            }
            // 显式端口（monitor.properties 显式项覆盖 profile 元数据；仅启用目标参与分配与冲突校验）
            Set<Integer> used = new HashSet<Integer>();
            used.add(7949); used.add(7959); used.add(8787);
            for (Target t : ts) if (t.enabled) used.add(t.port);
            for (Target t : ts) {
                if (!t.enabled) continue;
                String pre = t.name.toUpperCase(Locale.ROOT).replace('-', '_').replace('.', '_');
                int tp = firstInt(p, new String[]{"target." + t.name + ".arthas.telnetPort", "target." + t.name + ".telnetPort", pre + "_TELNET_PORT"}, -1);
                int hp = firstInt(p, new String[]{"target." + t.name + ".arthas.httpPort", "target." + t.name + ".httpPort", pre + "_HTTP_PORT"}, -1);
                if (tp > 0) t.telnetPort = tp;
                if (hp > 0) t.httpPort = hp;
                if (t.telnetPort > 0) used.add(t.telnetPort);
                if (t.httpPort > 0) used.add(t.httpPort);
            }
            // 自动分配缺失端口：3658 / 8563 起，避开已用与占用
            int nextTp = 3658, nextHp = 8563;
            for (Target t : ts) {
                if (!t.enabled) continue;
                if (t.telnetPort <= 0) {
                    while (used.contains(nextTp) || PortUtil.isListening("127.0.0.1", nextTp)) nextTp++;
                    t.telnetPort = nextTp; used.add(nextTp); nextTp++;
                }
                if (t.httpPort <= 0) {
                    while (used.contains(nextHp) || PortUtil.isListening("127.0.0.1", nextHp)) nextHp++;
                    t.httpPort = nextHp; used.add(nextHp); nextHp++;
                }
            }
            // 冲突检查（启用目标）
            Set<Integer> arthasPorts = new HashSet<Integer>();
            Set<Integer> bizPorts = new HashSet<Integer>();
            for (Target t : ts) if (t.enabled) bizPorts.add(t.port);
            for (Target t : ts) {
                if (!t.enabled) continue;
                if (t.telnetPort == t.httpPort) throw new MException("目标 " + t.name + " 的 Arthas telnet/http 端口相同: " + t.telnetPort, 1, JSON_OUT);
                if (bizPorts.contains(t.telnetPort) || bizPorts.contains(t.httpPort)) throw new MException("目标 " + t.name + " 的 Arthas 端口与业务端口冲突: telnet=" + t.telnetPort + " http=" + t.httpPort, 1, JSON_OUT);
                if (!arthasPorts.add(t.telnetPort) || !arthasPorts.add(t.httpPort)) {
                    throw new MException("Arthas 端口在多个目标间重复，请为每个目标配置不同的 telnet/http 端口", 1, JSON_OUT);
                }
            }
            c.targets = ts;
            // 路径与目标文件
            for (Target t : ts) {
                t.wpFile = resolve(new File(c.profileDir), t.profile + ".watchpoints");
                if (!t.wpFile.isFile()) {
                    File alt = new File(HOME, "conf/" + t.name + ".watchpoints");
                    if (alt.isFile()) t.wpFile = alt;
                }
                t.logFile = resolve(new File(c.logDir), t.name + "-perf.log");
            }
            return c;
        }
    }

    static File resolve(File dir, String path) {
        File f = new File(path);
        if (f.isAbsolute()) return f;
        return new File(dir.isAbsolute() ? dir : new File(HOME, dir.getPath()), f.getPath());
    }

    /** 读取 profiles/*.watchpoints 顶部的 #@key=value 元数据（业务端口 / Arthas 监听端口 / 是否启用） */
    static ProfileMeta readProfileMeta(File f) {
        ProfileMeta m = new ProfileMeta();
        List<String> lines;
        try { lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8); }
        catch (Exception e) { m.warns.add("读取元数据失败: " + e.getMessage()); return m; }
        int no = 0;
        for (String raw : lines) {
            no++;
            String line = raw.trim();
            if (!line.startsWith("#@")) continue;
            String body = line.substring(2).trim();
            int eq = body.indexOf('=');
            if (eq <= 0) { m.warns.add(f.getName() + " 第 " + no + " 行元数据指令格式错误（应为 #@key=value）: " + line); continue; }
            String keyRaw = body.substring(0, eq).trim();
            String key = keyRaw.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").replace(".", "");
            String val = body.substring(eq + 1).trim();
            int hash = val.indexOf('#');
            if (hash >= 0) val = val.substring(0, hash).trim();
            if ("port".equals(key) || "useport".equals(key) || "businessport".equals(key) || "serviceport".equals(key)) {
                m.port = metaPort(f, no, keyRaw, val);
            } else if ("telnetport".equals(key) || "arthastelnetport".equals(key)) {
                m.telnetPort = metaPort(f, no, keyRaw, val);
            } else if ("httpport".equals(key) || "arthashttpport".equals(key) || "webport".equals(key)) {
                m.httpPort = metaPort(f, no, keyRaw, val);
            } else if ("enabled".equals(key) || "enable".equals(key) || "active".equals(key)) {
                String v = val.toLowerCase(Locale.ROOT);
                if ("true".equals(v) || "1".equals(v) || "yes".equals(v) || "on".equals(v)) m.enabled = true;
                else if ("false".equals(v) || "0".equals(v) || "no".equals(v) || "off".equals(v)) m.enabled = false;
                else throw new MException(f.getName() + " 第 " + no + " 行 #@" + keyRaw + " 值非法: " + val + "（应为 true/false）", 1, JSON_OUT);
            } else {
                m.warns.add(f.getName() + " 第 " + no + " 行未知元数据指令 #@" + keyRaw + "（支持 port/telnetPort/httpPort/enabled），已忽略");
            }
        }
        return m;
    }

    static int metaPort(File f, int lineNo, String key, String val) {
        if (!val.matches("\\d{1,5}")) throw new MException(f.getName() + " 第 " + lineNo + " 行 #@" + key + " 端口非法: " + val + "（应为 1-65535）", 1, JSON_OUT);
        int p = Integer.parseInt(val);
        if (p < 1 || p > 65535) throw new MException(f.getName() + " 第 " + lineNo + " 行 #@" + key + " 端口超出范围: " + val + "（应为 1-65535）", 1, JSON_OUT);
        return p;
    }

    static final class Target {
        int port; String name; String profile;
        int telnetPort, httpPort;
        boolean enabled = true;
        List<String> metaWarnings = new ArrayList<String>();
        File wpFile; File logFile;
        public String toString() { return name + "(" + port + ")"; }
    }

    static final class ProfileMeta {
        int port = -1, telnetPort = -1, httpPort = -1;
        boolean enabled = true;
        List<String> warns = new ArrayList<String>();
    }

    static final class WP {
        String type, cls, mth, cond, desc; int line;
    }

    static List<WP> loadWatchpoints(Target t, List<String> errs, List<String> warns) {
        List<WP> out = new ArrayList<WP>();
        if (t.wpFile == null || !t.wpFile.isFile()) {
            errs.add("监控点文件不存在: " + t.wpFile);
            return out;
        }
        List<String> lines;
        try { lines = Files.readAllLines(t.wpFile.toPath(), StandardCharsets.UTF_8); }
        catch (Exception e) { errs.add("读取失败: " + e.getMessage()); return out; }
        Set<String> dup = new HashSet<String>();
        int no = 0;
        for (String raw : lines) {
            no++;
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] ps = line.split("\\|", -1);
            if (ps.length < 3) { errs.add("第 " + no + " 行字段不足（需 类型|类|方法|条件|说明）"); continue; }
            WP w = new WP();
            w.line = no;
            w.type = ps[0].trim().toLowerCase(Locale.ROOT);
            w.cls = ps[1].trim();
            w.mth = ps[2].trim();
            w.cond = ps.length > 3 ? ps[3].trim() : "";
            w.desc = ps.length > 4 ? ps[4].trim() : "";
            if (!Arrays.asList("monitor", "trace", "watch", "stack").contains(w.type)) { errs.add("第 " + no + " 行未知类型: " + w.type); continue; }
            if (!w.cls.matches("^[A-Za-z_][A-Za-z0-9_.$]*$")) { errs.add("第 " + no + " 行类名非法: " + w.cls); continue; }
            if (!w.mth.matches("^[A-Za-z_$<][A-Za-z0-9_$>]*$")) { errs.add("第 " + no + " 行方法名非法: " + w.mth); continue; }
            if (w.cond.indexOf('\n') >= 0 || w.cond.indexOf('\r') >= 0) { errs.add("第 " + no + " 行条件非法"); continue; }
            if ("monitor".equals(w.type) && !w.cond.isEmpty()) {
                if (!w.cond.matches("^[-A-Za-z0-9_ =./]+$")) { warns.add("第 " + no + " 行 monitor 第 4 段被当作额外参数: " + w.cond); }
            }
            if (!w.cond.isEmpty() && (w.cond.split("'", -1).length % 2 == 0)) { errs.add("第 " + no + " 行条件单引号未成对: " + w.cond); continue; }
            String key = w.type + "|" + w.cls + "|" + w.mth + "|" + w.cond;
            if (!dup.add(key)) { warns.add("第 " + no + " 行重复监控点，已忽略: " + w.type + " " + w.cls + "." + w.mth); continue; }
            out.add(w);
        }
        if (out.isEmpty() && errs.isEmpty()) warns.add("监控点文件无有效条目");
        return out;
    }

    static List<Target> selectTargets(List<String> pos) throws MException {
        return selectTargets(pos, false);
    }

    static List<Target> selectTargets(List<String> pos, boolean includeDisabled) throws MException {
        List<Target> out = new ArrayList<Target>();
        boolean all = pos == null || pos.isEmpty();
        if (all) {
            for (Target t : CFG.targets) if (includeDisabled || t.enabled) out.add(t);
            if (out.isEmpty()) throw new MException("没有启用的监控目标（检查 profiles/*.watchpoints 的 #@enabled）", 1, JSON_OUT);
            return out;
        }
        for (String a : pos) {
            if ("all".equalsIgnoreCase(a)) {
                for (Target t : CFG.targets) if ((includeDisabled || t.enabled) && !out.contains(t)) out.add(t);
                continue;
            }
            Target t = findTarget(a);
            if (t == null) throw new MException("未知目标: " + a + "（可选: " + targetList() + "）", 1, JSON_OUT);
            if (!t.enabled && !includeDisabled) {
                throw new MException("目标 " + t.name + " 已禁用（profiles/" + t.profile + ".watchpoints #@enabled=false），未执行；如需启用请修改该文件元数据", 1, JSON_OUT);
            }
            if (!out.contains(t)) out.add(t);
        }
        if (out.isEmpty()) throw new MException("没有启用的监控目标（检查 profiles/*.watchpoints 的 #@enabled）", 1, JSON_OUT);
        return out;
    }

    static Target selectTarget(String a) throws MException {
        Target t = findTarget(a);
        if (t == null) throw new MException("未知目标: " + a + "（可选: " + targetList() + "）", 1, JSON_OUT);
        if (!t.enabled) throw new MException("目标 " + t.name + " 已禁用（profiles/" + t.profile + ".watchpoints #@enabled=false），未执行；如需启用请修改该文件元数据", 1, JSON_OUT);
        return t;
    }

    static Target findTarget(String a) {
        for (Target t : CFG.targets) {
            if (a.equals(String.valueOf(t.port)) || a.equals(t.name) || a.equals(t.port + ":" + t.name)) return t;
        }
        return null;
    }

    static String targetList() {
        StringBuilder sb = new StringBuilder();
        for (Target t : CFG.targets) {
            if (!t.enabled) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(t.port).append(':').append(t.name);
        }
        return sb.toString();
    }

    // ==================== 结果与 JSON ====================

    static final class TargetState {
        Target target; int pid = -1; boolean processAlive; boolean attached; boolean isJava; boolean disableAttach;
        String exePath, cmdline; Jdk jdk = new Jdk();

        Map<String, Object> toMap(boolean detail) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", target.name);
            m.put("port", target.port);
            m.put("profile", target.profile);
            m.put("enabled", target.enabled);
            m.put("pid", pid > 0 ? pid : null);
            m.put("processAlive", processAlive);
            m.put("attached", attached);
            m.put("telnetPort", target.telnetPort > 0 ? target.telnetPort : null);
            m.put("httpPort", target.httpPort > 0 ? target.httpPort : null);
            m.put("webConsolePath", target.httpPort > 0 ? "/?port=" + target.httpPort : null);
            m.put("watchpoints", target.wpFile == null ? null : target.wpFile.getAbsolutePath());
            m.put("log", target.logFile == null ? null : target.logFile.getAbsolutePath());
            if (jdk != null) {
                m.put("javaHome", jdk.javaHome);
                m.put("javaBin", jdk.javaBin);
                m.put("jdkComplete", jdk.toolsOk);
                if (detail) m.put("jdkSource", jdk.source);
            }
            if (detail) {
                m.put("isJava", isJava);
                m.put("disableAttach", disableAttach);
                m.put("exePath", exePath);
                m.put("cmdline", cmdline == null ? null : (cmdline.length() > 500 ? cmdline.substring(0, 500) + "..." : cmdline));
            }
            return m;
        }
    }

    static final class AttachOutcome {
        boolean ok, ready; int tasks, classesLoaded, classesTotal; String error;
        List<Map<String, Object>> classList = new ArrayList<Map<String, Object>>();
    }

    static Map<String, Object> baseResult(Target t, TargetState st) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", t.name);
        m.put("port", t.port);
        m.put("profile", t.profile);
        m.put("enabled", t.enabled);
        m.put("pid", st.pid > 0 ? st.pid : null);
        m.put("telnetPort", t.telnetPort);
        m.put("httpPort", t.httpPort);
        m.put("webConsolePath", "/?port=" + t.httpPort);
        m.put("attached", st.attached);
        return m;
    }

    // ==================== 平台适配：端口→PID / 进程 / JDK ====================

    static final class PortUtil {
        static boolean isListening(String host, int port) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), 400);
                return true;
            } catch (Exception e) {
                return false;
            } finally {
                try { s.close(); } catch (Exception ignored) {}
            }
        }
        static boolean waitListening(int port, boolean want, int seconds) {
            String host = "127.0.0.1";
            long deadline = System.currentTimeMillis() + seconds * 1000L;
            do {
                if (isListening(host, port) == want) return true;
                try { Thread.sleep(300); } catch (Exception ignored) {}
            } while (System.currentTimeMillis() < deadline);
            return isListening(host, port) == want;
        }
    }

    static boolean waitPortState(int port, boolean want, int seconds) {
        return PortUtil.waitListening(port, want, seconds);
    }

    static final class PortFinder {
        static int findPidByPort(int port) {
            int pid = -1;
            if (!WIN) {
                pid = linuxProc(port);
                if (pid > 0) return pid;
                pid = unixFallback(port);
                return pid;
            } else {
                pid = windowsNetstat(port);
                if (pid > 0) return pid;
                return windowsPowerShellPort(port);
            }
        }

        static int linuxProc(int port) {
            if (!new File("/proc/net/tcp").canRead()) return -1;
            Set<String> inodes = new HashSet<String>();
            for (String f : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
                try {
                    List<String> lines = Files.readAllLines(Paths.get(f), StandardCharsets.US_ASCII);
                    for (int i = 1; i < lines.size(); i++) {
                        String[] tok = lines.get(i).trim().split("\\s+");
                        if (tok.length < 10) continue;
                        if (!"0A".equalsIgnoreCase(tok[3])) continue;
                        int idx = tok[1].lastIndexOf(':');
                        if (idx < 0) continue;
                        int lp;
                        try { lp = Integer.parseInt(tok[1].substring(idx + 1), 16); } catch (Exception e) { continue; }
                        if (lp == port && !"0".equals(tok[9])) inodes.add(tok[9]);
                    }
                } catch (Exception ignored) {}
            }
            if (inodes.isEmpty()) return -1;
            File proc = new File("/proc");
            String[] names = proc.list();
            if (names == null) return -1;
            for (String n : names) {
                if (!n.matches("\\d+")) continue;
                File[] fds = new File("/proc/" + n + "/fd").listFiles();
                if (fds == null) continue;
                for (File fd : fds) {
                    try {
                        String link = Files.readSymbolicLink(fd.toPath()).toString();
                        if (link.startsWith("socket:[")) {
                            String ino = link.substring(8, link.length() - 1);
                            if (inodes.contains(ino)) return Integer.parseInt(n);
                        }
                    } catch (Exception ignored) {}
                }
            }
            return -1;
        }

        static int unixFallback(int port) {
            ExecResult r = Proc.runQuiet(false, "ss", "-lntp");
            int pid = parseSs(r.out, port);
            if (pid > 0) return pid;
            r = Proc.runQuiet(false, "netstat", "-lntp");
            pid = parseNetstatUnix(r.out, port);
            if (pid > 0) return pid;
            for (String bin : new String[]{"lsof", "fuser"}) {
                if ("lsof".equals(bin)) {
                    r = Proc.runQuiet(false, "lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN", "-t");
                    if (!r.out.trim().isEmpty()) {
                        String first = r.out.trim().split("\\s+")[0];
                        if (first.matches("\\d+")) return Integer.parseInt(first);
                    }
                }
            }
            return -1;
        }

        static int parseSs(String out, int port) {
            Pattern p = Pattern.compile(":" + port + "(?:\\s|$).*?pid=(\\d+)");
            for (String line : out.split("\\r?\\n")) {
                if (!line.contains(":" + port)) continue;
                Matcher m = p.matcher(line);
                if (m.find()) return Integer.parseInt(m.group(1));
            }
            return -1;
        }

        static int parseNetstatUnix(String out, int port) {
            for (String line : out.split("\\r?\\n")) {
                if (!line.contains(":" + port)) continue;
                Matcher m = Pattern.compile("\\s(\\d+)/").matcher(line);
                if (m.find()) return Integer.parseInt(m.group(1));
            }
            return -1;
        }

        static int windowsNetstat(int port) {
            ExecResult r = Proc.runQuiet(true, "netstat", "-ano");
            String out = r.out;
            for (String line : out.split("\\r?\\n")) {
                String s = line.trim();
                if (s.isEmpty()) continue;
                String[] tok = s.split("\\s+");
                if (tok.length < 5) continue;
                if (!"TCP".equalsIgnoreCase(tok[0])) continue;
                String local = tok[1];
                int idx = local.lastIndexOf(':');
                if (idx < 0) continue;
                int lp;
                try { lp = Integer.parseInt(local.substring(idx + 1)); } catch (Exception e) { continue; }
                if (lp != port) continue;
                if (!"LISTENING".equalsIgnoreCase(tok[3])) continue;
                try { return Integer.parseInt(tok[4]); } catch (Exception ignored) {}
            }
            return -1;
        }

        static int windowsPowerShellPort(int port) {
            ExecResult r = Proc.runQuiet(true, "powershell", "-NoProfile", "-Command",
                    "(Get-NetTCPConnection -State Listen -LocalPort " + port + " -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty OwningProcess)");
            String s = r.out.replace("\uFEFF", "").trim();
            if (s.matches("\\d+")) return Integer.parseInt(s);
            return -1;
        }
    }

    static final class ProcInfo {
        String exePath, cmdline;
    }

    static final class Proc {
        static boolean alive(int pid) {
            if (pid <= 0) return false;
            if (!WIN) return new File("/proc/" + pid).isDirectory();
            ExecResult r = runQuiet(true, "tasklist", "/FI", "PID eq " + pid, "/NH");
            String o = r.out.trim();
            return o.matches("(?s).*\\b" + pid + "\\b.*") && !o.toLowerCase(Locale.ROOT).contains("no tasks");
        }

        static ProcInfo info(int pid) {
            ProcInfo pi = new ProcInfo();
            if (!WIN) {
                try {
                    byte[] b = Files.readAllBytes(Paths.get("/proc/" + pid + "/cmdline"));
                    StringBuilder sb = new StringBuilder();
                    for (byte x : b) sb.append(x == 0 ? ' ' : (char) (x & 0xff));
                    pi.cmdline = sb.toString().trim();
                } catch (Exception ignored) {}
                try {
                    pi.exePath = Files.readSymbolicLink(Paths.get("/proc/" + pid + "/exe")).toString();
                } catch (Exception ignored) {}
                if (None(pi.exePath) && !None(pi.cmdline)) pi.exePath = pi.cmdline.split("\\s+")[0];
                return pi;
            }
            // Windows: PowerShell CIM（Win7/2008 无 CIM 时回退 wmic）
            ExecResult r = runQuiet(true, "powershell", "-NoProfile", "-Command",
                    "$p=Get-CimInstance Win32_Process -Filter 'ProcessId=" + pid + "' -ErrorAction SilentlyContinue; if($p){'EXE='+$p.ExecutablePath; 'CMD='+$p.CommandLine}");
            String o = r.out;
            if (o == null || o.trim().isEmpty()) {
                r = runQuiet(true, "wmic", "process", "where", "ProcessId=" + pid, "get", "ExecutablePath,CommandLine", "/format:list");
                o = r.out;
                for (String line : o.split("\\r?\\n")) {
                    line = line.trim();
                    if (line.startsWith("ExecutablePath=")) pi.exePath = line.substring("ExecutablePath=".length()).trim();
                    if (line.startsWith("CommandLine=")) pi.cmdline = line.substring("CommandLine=".length()).trim();
                }
            } else {
                for (String line : o.split("\\r?\\n")) {
                    line = line.trim();
                    if (line.startsWith("EXE=")) pi.exePath = emptyToNull(line.substring(4).trim());
                    if (line.startsWith("CMD=")) pi.cmdline = emptyToNull(line.substring(4).trim());
                }
            }
            if (None(pi.cmdline)) {
                ExecResult r2 = runQuiet(true, "wmic", "process", "where", "ProcessId=" + pid, "get", "CommandLine", "/value");
                for (String line : r2.out.split("\\r?\\n")) if (line.trim().startsWith("CommandLine=")) pi.cmdline = line.trim().substring(12).trim();
            }
            return pi;
        }

        static boolean isJava(ProcInfo pi) {
            if (pi == null) return false;
            String exe = pi.exePath == null ? "" : pi.exePath.toLowerCase(Locale.ROOT);
            String base = exe.replace('\\', '/');
            int i = base.lastIndexOf('/');
            if (i >= 0) base = base.substring(i + 1);
            if (base.equals("java") || base.equals("java.exe") || base.equals("javaw.exe") || base.equals("javaw")) return true;
            if (pi.cmdline != null) {
                String first = pi.cmdline.trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
                String fb = first.replace('\\', '/');
                int j = fb.lastIndexOf('/');
                if (j >= 0) fb = fb.substring(j + 1);
                if (fb.startsWith("java")) return true;
            }
            return !None(pi.exePath) && exe.contains("java");
        }

        static ExecResult runQuiet(boolean mergeErr, String... cmd) {
            try {
                List<String> l = Arrays.asList(cmd);
                return exec(l, 5000, mergeErr);
            } catch (Exception e) {
                ExecResult r = new ExecResult();
                r.rc = -1; r.out = "";
                return r;
            }
        }

        static ExecResult exec(List<String> cmd, long timeoutMs, boolean mergeErr) throws Exception {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (mergeErr) pb.redirectErrorStream(true);
            final Process p = pb.start();
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread t = new Thread(new Runnable() { public void run() {
                byte[] b = new byte[4096]; int n;
                try { InputStream in = p.getInputStream(); while ((n = in.read(b)) > 0) buf.write(b, 0, n); } catch (Exception ignored) {}
            }});
            t.start();
            boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) { p.destroyForcibly(); }
            try { t.join(1500); } catch (Exception ignored) {}
            ExecResult r = new ExecResult();
            r.rc = done ? p.exitValue() : -1;
            r.out = decodeNative(buf.toByteArray());
            r.timedOut = !done;
            return r;
        }
    }

    static final class Jdk {
        String javaHome, javaBin, source = "none", error = "未找到 Java";
        boolean toolsOk;
        static Jdk resolve(ProcInfo pi) {
            Jdk j = new Jdk();
            List<String[]> cands = new ArrayList<String[]>(); // home, source
            if (!None(CFG.javaHome)) {
                File h = new File(CFG.javaHome);
                if (h.getName().equalsIgnoreCase("bin")) h = h.getParentFile();
                cands.add(new String[]{h.getAbsolutePath(), "config:monitor.javaHome"});
            }
            if (pi != null && !None(pi.exePath)) {
                File exe = new File(pi.exePath);
                File bin = exe.getParentFile();
                if (bin != null && bin.getParentFile() != null) cands.add(new String[]{bin.getParentFile().getAbsolutePath(), "targetProcess"});
            }
            String envJh = System.getenv("JAVA_HOME");
            if (!None(envJh)) cands.add(new String[]{new File(envJh).getAbsolutePath(), "env:JAVA_HOME"});
            String cur = System.getProperty("java.home", "");
            if (!None(cur)) {
                File h = new File(cur);
                if ("jre".equalsIgnoreCase(h.getName()) && h.getParentFile() != null) h = h.getParentFile();
                cands.add(new String[]{h.getAbsolutePath(), "controllerJava"});
            }
            Jdk partial = null;
            for (String[] c : cands) {
                File home = new File(c[0]);
                File bin = new File(home, WIN ? "bin/java.exe" : "bin/java");
                if (!bin.isFile()) {
                    // 可能 home 直接给了 jre 目录
                    File jreBin = new File(home, WIN ? "jre/bin/java.exe" : "jre/bin/java");
                    if (!jreBin.isFile()) continue;
                    bin = jreBin;
                }
                boolean tools = toolsJar(home) != null;
                String binPath = bin.getAbsolutePath();
                if (tools) {
                    j.javaHome = home.getAbsolutePath();
                    j.javaBin = binPath;
                    j.toolsOk = true;
                    j.source = c[1];
                    j.error = "";
                    return j;
                } else if (partial == null) {
                    partial = new Jdk();
                    partial.javaHome = home.getAbsolutePath();
                    partial.javaBin = binPath;
                    partial.source = c[1];
                    partial.toolsOk = false;
                    partial.error = "缺少 " + (WIN ? "lib\\tools.jar" : "lib/tools.jar") + "（" + home + "）";
                }
            }
            if (partial != null) return partial;
            return j;
        }
        static File toolsJar(File home) {
            File a = new File(home, "lib/tools.jar");
            if (a.isFile()) return a;
            if (home.getParentFile() != null) {
                File b = new File(home.getParentFile(), "lib/tools.jar");
                if (b.isFile()) return b;
            }
            return null;
        }
    }

    static String procOwner(int pid) {
        try { return Files.getOwner(Paths.get("/proc/" + pid)).getName(); }
        catch (Exception e) { return null; }
    }

    // ==================== 日志轮转 ====================

    static void rotateIfNeeded(Target t) throws Exception {
        File f = t.logFile;
        if (!f.isFile()) return;
        if (f.length() <= CFG.logMaxBytes) return;
        if (PortUtil.isListening("127.0.0.1", t.telnetPort)) return; // 运行中不轮转（Arthas 持有文件句柄）
        List<String> tail = tailLines(f, CFG.keepTailLines);
        File archDir = new File(f.getParentFile(), "archive");
        archDir.mkdirs();
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        File arch = new File(archDir, t.name + "-perf-" + ts + ".log.gz");
        gzipFile(f, arch);
        writeUtf8(f, joinLines(tail) + (tail.isEmpty() ? "" : "\n"));
        File[] archs = archDir.listFiles(new FilenameFilter() {
            public boolean accept(File d, String n) { return n.startsWith(t.name + "-perf-") && n.endsWith(".log.gz"); }
        });
        if (archs != null && archs.length > CFG.archiveKeep) {
            Arrays.sort(archs, new Comparator<File>() { public int compare(File a, File b) { return Long.compare(a.lastModified(), b.lastModified()); } });
            for (int i = 0; i < archs.length - CFG.archiveKeep; i++) archs[i].delete();
        }
    }

    static List<String> tailLines(File f, int n) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            long len = raf.length();
            if (len == 0) return new ArrayList<String>();
            long pos = len;
            int lines = 0;
            int chunk = 64 * 1024;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while (pos > 0 && lines <= n) {
                int read = (int) Math.min(chunk, pos);
                pos -= read;
                raf.seek(pos);
                byte[] b = new byte[read];
                raf.readFully(b);
                // 在 b 前拼接
                ByteArrayOutputStream nb = new ByteArrayOutputStream();
                nb.write(b); nb.write(out.toByteArray());
                out = nb;
                lines = 0;
                byte[] tmp = out.toByteArray();
                for (int i = 0; i < tmp.length; i++) if (tmp[i] == '\n') lines++;
            }
            String all = new String(out.toByteArray(), StandardCharsets.UTF_8);
            String[] arr = all.split("\\r?\\n", -1);
            List<String> res = new ArrayList<String>();
            int start = Math.max(0, arr.length - 1 - n);
            for (int i = start; i < arr.length; i++) {
                if (i == arr.length - 1 && arr[i].isEmpty()) continue;
                res.add(arr[i]);
            }
            return res;
        } finally { raf.close(); }
    }

    static void gzipFile(File in, File out) throws Exception {
        try (InputStream is = new FileInputStream(in); GZIPOutputStream gz = new GZIPOutputStream(new FileOutputStream(out))) {
            byte[] b = new byte[16384]; int n;
            while ((n = is.read(b)) > 0) gz.write(b, 0, n);
        }
    }

    static List<String> recentStats(File lf) throws Exception {
        List<String> all = Files.readAllLines(lf.toPath(), StandardCharsets.UTF_8);
        List<String> rows = new ArrayList<String>();
        for (int i = 0; i < all.size(); i++) {
            String line = all.get(i);
            // 统计行首行：以空格 + 日期开头，且下一行或同行包含 total 数字；这里收集以日期开头且包含多个数字的块
            if (line.matches("^\\s+\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}.*")) {
                // 合并后续折行直到空行或分隔线
                StringBuilder sb = new StringBuilder(line.trim());
                int j = i + 1;
                while (j < all.size()) {
                    String nx = all.get(j);
                    if (nx.trim().isEmpty() || nx.startsWith("---") || nx.matches("^\\s+\\d{4}-\\d{2}-\\d{2}\\s.*")) break;
                    sb.append(' ').append(nx.trim());
                    j++;
                }
                String merged = sb.toString().replaceAll("\\s+", " ");
                // 有调用：倒数 5/6 个字段非全 0
                Matcher m = Pattern.compile("(\\d+)\\s+(\\d+)\\s+(\\d+)\\s+([\\d.]+)\\s+([\\d.]+)%?\\s*$").matcher(merged);
                if (m.find()) {
                    int total = Integer.parseInt(m.group(1));
                    if (total > 0) rows.add(merged);
                    i = j - 1;
                }
            }
        }
        if (rows.size() > 2) return new ArrayList<String>(rows.subList(rows.size() - 2, rows.size()));
        return rows;
    }

    // ==================== 小工具 ====================

    static final class MException extends RuntimeException {
        final int code; final boolean json;
        MException(String msg, int code, boolean json) { super(msg); this.code = code; this.json = json; }
    }

    static File arthasBoot() {
        return new File(HOME, "lib/arthas/arthas-boot.jar");
    }

    static File resolveHome() {
        String h = System.getProperty("monitor.home");
        if (None(h)) h = System.getenv("MONITOR_HOME");
        if (!None(h)) return new File(h).getAbsoluteFile();
        try {
            URL u = Monitor.class.getProtectionDomain().getCodeSource().getLocation();
            File f = new File(u.toURI());
            if (f.isFile()) return f.getParentFile().getParentFile();
        } catch (Exception ignored) {}
        return new File(".").getAbsoluteFile();
    }

    static boolean maybeReexecAsRunAs(String[] argv) throws Exception {
        if (WIN || None(CFG.runAs)) return false;
        if (!None(System.getenv("MONITOR_REEXEC"))) return false;
        String curUser = System.getProperty("user.name", "");
        if (CFG.runAs.equals(curUser)) return false;
        if (!"root".equals(curUser)) return false;
        // 确认 runAs 用户存在
        ExecResult idr = Proc.runQuiet(true, "id", "-u", CFG.runAs);
        if (idr.rc != 0 || idr.out.trim().isEmpty()) throw new MException("monitor.runAs 用户不存在: " + CFG.runAs, 1, JSON_OUT);
        String javaBin = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
        StringBuilder sb = new StringBuilder();
        sb.append("MONITOR_REEXEC=1 ").append(shQuote(javaBin));
        sb.append(" -Dmonitor.home=").append(shQuote(HOME.getAbsolutePath()));
        sb.append(" -Dfile.encoding=UTF-8 ");
        URL u = Monitor.class.getProtectionDomain().getCodeSource().getLocation();
        File loc = null;
        try { loc = new File(u.toURI()); } catch (Exception ignored) {}
        if (loc != null && loc.isFile()) {
            sb.append("-jar ").append(shQuote(loc.getAbsolutePath()));
        } else {
            sb.append("-cp ").append(shQuote(System.getProperty("java.class.path"))).append(" Monitor");
        }
        for (String a : argv) sb.append(' ').append(shQuote(a));
        ProcessBuilder pb = new ProcessBuilder("su", "-s", "/bin/sh", "-", CFG.runAs, "-c", sb.toString());
        pb.inheritIO();
        Process p = pb.start();
        int rc = p.waitFor();
        System.exit(rc);
        return true;
    }

    static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static void sendLine(OutputStream os, String line) throws Exception {
        os.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    static String quoteRedir(File f) {
        String p = f.getAbsolutePath().replace('\\', '/');
        if (p.indexOf(' ') >= 0) return "\"" + p + "\"";
        return p;
    }

    static String decodeNative(byte[] b) {
        if (b == null || b.length == 0) return "";
        try {
            CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return dec.decode(ByteBuffer.wrap(b)).toString();
        } catch (Exception e) {
            try { return new String(b, Charset.forName(WIN ? "GBK" : "ISO-8859-1")); }
            catch (Exception e2) { return new String(b, Charset.defaultCharset()); }
        }
    }

    static void appendUtf8(File f, String s) throws Exception {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8)) { w.write(s); }
    }

    static void writeUtf8(File f, String s) throws Exception {
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f, false), StandardCharsets.UTF_8)) { w.write(s); }
    }

    static String joinLines(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) { if (i > 0) sb.append('\n'); sb.append(lines.get(i)); }
        sb.append('\n');
        return sb.toString();
    }

    static void addIssue(List<Map<String, Object>> list, String level, String msg) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("level", level);
        m.put("message", msg);
        list.add(m);
    }

    static int parseInt(String s, int def, String label) {
        if (None(s)) return def;
        try { return Integer.parseInt(s.trim()); }
        catch (Exception e) { throw new MException(label + " 必须是数字: " + s, 1, JSON_OUT); }
    }

    static int intProp(Properties p, String k, int def) {
        String v = p.getProperty(k);
        if (None(v)) return def;
        try { return Integer.parseInt(unquote(v).trim()); } catch (Exception e) { return def; }
    }

    static int firstInt(Properties p, String[] keys, int def) {
        for (String k : keys) {
            String v = p.getProperty(k);
            if (None(v)) continue;
            try { return Integer.parseInt(unquote(v).trim()); } catch (Exception ignored) {}
        }
        return def;
    }

    static String strProp(Properties p, String k, String def) {
        String v = p.getProperty(k);
        if (v == null) return def;
        v = unquote(v);
        return v;
    }

    static String unquote(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.length() >= 2) {
            char a = s.charAt(0), b = s.charAt(s.length() - 1);
            if ((a == '"' && b == '"') || (a == '\'' && b == '\'')) return s.substring(1, s.length() - 1);
        }
        return s;
    }

    static long parseSize(String s) {
        s = s.trim().toUpperCase(Locale.ROOT);
        long mul = 1;
        if (s.endsWith("KB")) { mul = 1024; s = s.substring(0, s.length() - 2); }
        else if (s.endsWith("MB")) { mul = 1024L * 1024; s = s.substring(0, s.length() - 2); }
        else if (s.endsWith("GB")) { mul = 1024L * 1024 * 1024; s = s.substring(0, s.length() - 2); }
        else if (s.endsWith("B")) { s = s.substring(0, s.length() - 1); }
        try { return Long.parseLong(s.trim()) * mul; } catch (Exception e) { return 30L * 1024 * 1024; }
    }

    static String defaultName(int port) {
        if (port == 7940) return "jboss";
        if (port == 7950) return "web";
        if (port == 7960) return "ws";
        return "p" + port;
    }

    static boolean None(String s) { return s == null || s.trim().isEmpty(); }
    static String nullToEmpty(String s) { return s == null ? "" : s; }
    static String emptyToNull(String s) { return s == null || s.trim().isEmpty() ? null : s.trim(); }
    static String humanSize(long n) {
        if (n < 1024) return n + "B";
        if (n < 1024 * 1024) return String.format("%.1fK", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format("%.1fM", n / (1024.0 * 1024));
        return String.format("%.1fG", n / (1024.0 * 1024 * 1024));
    }

    // ---- JSON 输出 ----
    static String toJson(Object o) {
        StringBuilder sb = new StringBuilder();
        jsonWrite(sb, o);
        return sb.toString();
    }
    @SuppressWarnings("unchecked")
    static void jsonWrite(StringBuilder sb, Object o) {
        if (o == null) sb.append("null");
        else if (o instanceof String) jstr(sb, (String) o);
        else if (o instanceof Number || o instanceof Boolean) sb.append(o.toString());
        else if (o instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<Object, Object> e : ((Map<Object, Object>) o).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                jstr(sb, String.valueOf(e.getKey()));
                sb.append(':');
                jsonWrite(sb, e.getValue());
            }
            sb.append('}');
        } else if (o instanceof Iterable) {
            sb.append('[');
            boolean first = true;
            for (Object x : (Iterable<Object>) o) { if (!first) sb.append(','); first = false; jsonWrite(sb, x); }
            sb.append(']');
        } else if (o instanceof Object[]) {
            sb.append('[');
            Object[] arr = (Object[]) o;
            for (int i = 0; i < arr.length; i++) { if (i > 0) sb.append(','); jsonWrite(sb, arr[i]); }
            sb.append(']');
        } else jstr(sb, o.toString());
    }
    static void jstr(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }
    static String jstr(String s) {
        StringBuilder sb = new StringBuilder(); jstr(sb, s); return sb.toString();
    }
}
