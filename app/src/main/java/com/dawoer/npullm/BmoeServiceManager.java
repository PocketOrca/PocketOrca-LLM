package com.dawoer.npullm;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * vc105: bmoe 对外服务进程管理器（服务页 MoE 模型「启动服务」）。
 *
 * 拉起 bmoe-http-bridge（OpenAI 兼容端点 /v1 + /health），由 bridge 再 spawn
 * libbmoecli.so --session 引擎。与 1006/1007 在 S25 adb 域验证过的"外挂桥"同
 * 一形态，只是两件产物改由 APK jniLibs 携带：
 *   - libbmoehttp.so = bridge（自包含，无 libggml/libllama 依赖）
 *   - libbmoecli.so  = bmoe CLI（+ lbm* 闭包，vc74 等长改名纪律）
 *
 * 关键机制：
 *  - bionic 对绝对路径 exec 不搜可执行文件所在目录解析 NEEDED → LD_LIBRARY_PATH
 *    必须前置闭包软链目录（linkClosureDir，vc75/vc76 铁律），CLI 由 bridge spawn
 *    时继承同一 LD（BMOE_CLI 绝对路径，buildCommand 语义由 bridge 侧负责）。
 *  - 进程树 = app → bridge → CLI：CLI 带 PR_SET_PDEATHSIG(SIGKILL)，bridge 被
 *    SIGKILL 时引擎随之退出；bridge 本体由 stop() destroy + 宽限 destroyForcibly。
 *  - readiness = GET /health 直到 ready=true（15G 级模型冷载数分钟级，上限 10min），
 *    /health 免鉴权（探活语义），cli_pid 从 health 读回作兜底 kill。
 */
final class BmoeServiceManager {

    /** vc105: launch config — 与共享参数区一一对应（无 bmoe 专属参数）。 */
    static final class Cfg {
        final String modelPath;   // 解析后的真实 /data 路径（vc84 resolveModelPath 之后）
        final int port;           // 共享「端口」输入框
        final int ctx;            // 共享上下文档位 → BMOE_CTX
        final int threads;        // 共享「CPU 线程」→ BMOE_THREADS
        final boolean think;      // 共享「深度思考」开关 → BMOE_THINK（默认关）
        final boolean publicOn;   // 共享「端口对外开放」→ 0.0.0.0 / 127.0.0.1
        final String apiKey;      // 共享「本地服务Key」→ BMOE_API_KEY（空=不鉴权）
        Cfg(String modelPath, int port, int ctx, int threads, boolean think,
            boolean publicOn, String apiKey) {
            this.modelPath = modelPath; this.port = port; this.ctx = ctx;
            this.threads = threads; this.think = think;
            this.publicOn = publicOn; this.apiKey = apiKey;
        }
    }

    /** host = LlamaServerManager 的回调面（logLine/pushState 转发）。 */
    interface Host {
        void bmoeLog(String line);
        void bmoeReady(String base);
        void bmoeFailed(String why);
    }

    // vc114 定稿（vc116 回退 vc115）：CPU prefill。90min 天花板是 NPU prefill
    // 专属（首建 repack ~1h），CPU 启动 READY 只需 1-3min，真 wedge 也用不了
    // 90min——回退同时恢复 10min。
    private static final long READY_TIMEOUT_MS = 600_000L;
    /** vc107: 1007 官方文档定稿档（start.sh 同款）——dense=anon（refault 走 zram
     *  不经 flash）+ 固定专家缓存 3072MiB。vc106 的 warm+auto 是官方明令废弃档：
     *  auto 在 S25 算出 ~6GB 缓存=LMKD 头号猎物死法，且 warm 预热期前两发
     *  20.3/17.1s vs anon 9.8-10.8s（1010 S25 同二进制 A/B 实测）。
     *  注意 --overlap 无参、--dense-weights anon 无参，--cache-mb 3072 带值。
     *  vc116 回退 vc115 的 NPU prefill 旗标（判定实验 1014 全链路激活，
     *  但装机实测未出判定结论前不进发布包；待判定：首建 warmup 后暖启是否秒级）。
     *  回退后 = vc114 热修定稿档，历史等价字节。 */
    private static final String CLI_ARGS_FIXED =
            "--moe-stream --dense-weights anon --cache-mb 3072 --overlap";

    /** vc109: 桥看门狗两面墙 env（bmoe-http-bridge Config 构造时 getenv 读取）。
     *  默认 180/600 会 cancel 2.5K+ tok 的 CPU prefill（引擎 prefill 期间不发行协议行，
     *  1010 死区实测）→ 拉高到 900/1800；CLI 子进程继承同一 env（上限语义对齐）。 */
    static final String ENV_STALL_WALL = "900";
    static final String ENV_TOTAL_WALL = "1800";

    /* ---------- vc247 (WP2): bmoe-server 模式 ---------- */

    /** vc247: 引擎模式开关（prefs key「bmoe.engine」，server|bridge，默认 server）。
     *  bridge = vc105 起的 bmoe-http-bridge→CLI 两进程旧路（回退通道，语义不变）。 */
    static final String PREF_ENGINE_MODE = "bmoe.engine";
    static final String ENGINE_MODE_SERVER = "server";
    static final String ENGINE_MODE_BRIDGE = "bridge";

    /** vc247: server 固定旗面（BRIEF §WP2 定稿档；think 由开关动态决定）。 */
    static String[] serverFixedArgs(boolean think) {
        java.util.List<String> a = new java.util.ArrayList<>();
        a.add("--moe-stream");
        a.add("--overlap");
        a.add("--cache-mb");
        a.add("3072");
        // vc251 (WP3): HTP0 prefill——vc253 (1216) 撤下：真机实测 app uid 沙箱内
        // fastrpc 会话在第一次设备图计算必挂（dspqueue_read failed 0x2e，flush_pending
        // ggml_abort，exit 134，重启无效），同模型同旗标在 adb shell 身份下全程跑通
        // （含 ubatch 2048 confirmation 通过）→ uid 层 DMABUF/fastrpc 限制，非 NPU
        // 硬件故障、非量化白名单、非内存压力。官方 --prefill-best-effort 救不了
        // ggml_abort。CPU prefill 基线（vc250 行为）不变；vc252 保留引擎日志直落
        // Download + htp-env 注入口，日后上游修复可用 Download/npullm-htp-env.json
        // 调 GGML_HEXAGON_* 免重打包。
        if (!think) a.add("--no-think");
        return a.toArray(new String[0]);
    }

    /** vc247: server 完整 argv（exe + 连接/模型参数 + 固定旗面），纯函数供 JVM 测试。 */
    static String[] serverArgv(String exePath, Cfg cfg) {
        java.util.List<String> a = new java.util.ArrayList<>();
        a.add(exePath);
        a.add("--host");
        a.add(cfg.publicOn ? "0.0.0.0" : "127.0.0.1");
        a.add("--port");
        a.add(String.valueOf(cfg.port));
        if (cfg.apiKey != null && !cfg.apiKey.isEmpty()) {
            a.add("--api-key");
            a.add(cfg.apiKey);
        }
        a.add("-m");
        a.add(cfg.modelPath);
        a.add("-c");
        a.add(String.valueOf(cfg.ctx));
        a.add("-t");
        a.add(String.valueOf(cfg.threads));
        for (String s : serverFixedArgs(cfg.think)) a.add(s);
        return a.toArray(new String[0]);
    }

    /** vc248: sbm 前缀文件名 → 扫描/还原用真名。sbm soname 改写后（lib→sbm 等长
     *  dynstr），sbm* 文件名即 soname 本体，NEEDED 同名解析；仅两处仍需真名别名：
     *  - cpu 变体：ggml_backend_load_best 按 libggml-cpu- 前缀扫变体；
     *  - hexagon：load_best 兜底按精确名 libggml-hexagon.so 找。
     *  skel（fastrpc ADSP 按精确文件名）还原为真名副本，机制不变。 */
    static String serverNativeName(String jniName) {
        if (jniName.startsWith("sbm")) return "lib" + jniName.substring(3);
        return jniName;
    }

    /** vc248: 扫描别名真名——sbm 文件在 cwd 扫描目录里需要以 lib* 真名出现时用。 */
    static String serverScanAlias(String jniName) {
        return serverNativeName(jniName);
    }

    private Process proc;
    private volatile boolean running;
    private volatile int cliPid = -1;   // /health 读回的引擎 pid（兜底 kill）
    private Thread healthThread;

    synchronized boolean alive() {
        return running && proc != null && proc.isAlive();
    }

    /** vc247: 引擎模式读取（prefs「bmoe.engine」，缺省 server；读失败落 server 不抛）。 */
    static String bmoeEngineMode() {
        try {
            return AppCtx.get().getSharedPreferences(PREF_ENGINE_MODE, Context.MODE_PRIVATE)
                    .getString(PREF_ENGINE_MODE, ENGINE_MODE_SERVER);
        } catch (Throwable t) {
            return ENGINE_MODE_SERVER;
        }
    }

    synchronized void start(final Cfg cfg, final Host host) {
        if (running) return;
        if (!"server".equals(bmoeEngineMode())) {
            startBridge(cfg, host); // vc105 起的 bridge→CLI 旧路（vc247 起为回退通道）
            return;
        }
        startServer(cfg, host);
    }

    /** vc248: 把 server 闭包以软链农场形式暴露到 cacheDir/bmoe-srv-dist。
     *  vc247 教训（真机 error=13）：targetSdk≥29 W^X 禁令禁止 exec 应用可写目录
     *  （/data/user/0/... 含 cache/）下的文件，cache 内复制+exec 必死。vc248 定案：
     *  - exe = nativeLibraryDir/libbmoe-server.so（只读挂载 exec 放行，llama-server
     *    同款先例），不再复制；
     *  - 闭包库 jniLibs 内 soname 已等长改写 lib→sbm（本树 build.sh），NEEDED 同名
     *    解析靠 dist 内同名软链 → nativeDir/sbm*；
     *  - cwd 扫描别名：ggml_backend_load_best 只扫 exe 目录与 cwd——cpu 变体按
     *    libggml-cpu- 前缀、hexagon 按精确名 libggml-hexagon.so，各自以真名软链
     *    暴露在 cwd（=distDir，由 ProcessBuilder.directory 设定），llama.cpp 档
     *    同名库已改写 llx* 前缀，两世界互扫不见对方。
     *  - skel：fastrpc ADSP 按精确文件名，真名副本机制不变（vc115 先例）。
     *  QTI 驱动链软链不变。 */
    static String linkServerClosureDir(File cacheDir, String nativeDir, java.util.List<String> logs) {
        try {
            File dir = new File(cacheDir, "bmoe-srv-dist");
            dir.mkdirs();
            // vc248: 整目录清空重建——vc247 的真名副本残留会被 cwd 扫描误吃（如
            // 旧 libggml-cpu-android_* 副本污染 llama 档、旧 libggml* 污染本档）
            File[] stale = dir.listFiles();
            if (stale != null) {
                for (File s : stale) {
                    try {
                        if (s.isDirectory()) {
                            File[] inner = s.listFiles();
                            if (inner != null) for (File i : inner) java.nio.file.Files.deleteIfExists(i.toPath());
                        }
                        java.nio.file.Files.deleteIfExists(s.toPath());
                    } catch (java.io.IOException ignored) {}
                }
            }
            File nat = new File(nativeDir);
            String[] jni = nat.list();
            if (jni == null) return null;
            int n = 0;
            for (String f : jni) {
                File src = new File(nat, f);
                if (f.startsWith("sbmggml-htp-v")) {
                    // skel：真名副本（fastrpc 不走软链也成立的 vc247 已证路径）
                    File dst = new File(dir, serverNativeName(f));
                    if (!dst.canRead() || dst.length() != src.length()
                            || dst.lastModified() != src.lastModified()) {
                        java.nio.file.Files.deleteIfExists(dst.toPath());
                        java.nio.file.Files.copy(src.toPath(), dst.toPath(),
                                java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                    }
                    n++;
                } else if (f.equals("libbmoe-server.so") || !f.startsWith("sbm")) {
                    continue; // exe 在 nativeDir 原地 exec；llama/vendor 世界不碰
                } else {
                    // NEEDED 同名软链（soname=文件名）
                    link(dir, f, src);
                    n++;
                    if (f.startsWith("sbmggml-cpu-android_")) {
                        // 变体扫描别名（load_best 按 libggml-cpu- 前缀枚举）
                        link(dir, serverScanAlias(f), src);
                    } else if (f.equals("sbmggml-hexagon.so")) {
                        // hexagon 兜底精确名别名
                        link(dir, serverScanAlias(f), src);
                    }
                }
            }
            // vc115 同款 QTI 驱动链（Hexagon backend 运行期 dlopen）
            String[] qti = {"libcdsprpc.so", "vendor.qti.hardware.dsp-V1-ndk.so",
                    "libdmabufheap.so", "libvmmem.so", "libhardware.so"};
            for (String f : qti) {
                File src = new File(nat, f);
                if (!src.canRead()) continue; // 不在 APK → 跳过（prefill 退 CPU，诚实降级）
                java.nio.file.Path link = new File(dir, f).toPath();
                try { java.nio.file.Files.deleteIfExists(link); } catch (java.io.IOException ignored) {}
                java.nio.file.Files.createSymbolicLink(link, src.toPath());
            }
            if (logs != null) logs.add("[bmoe-srv-dist] restored " + n + " libs -> " + dir);
            return dir.getPath();
        } catch (Throwable t) {
            if (logs != null) logs.add("[bmoe-srv-dist] 还原失败: " + t);
            return null;
        }
    }

    /** vc248: 幂等软链（先删后建；vc247 时代的真名副本会被清掉）。 */
    private static void link(File dir, String name, File target) throws java.io.IOException {
        java.nio.file.Path link = new File(dir, name).toPath();
        try { java.nio.file.Files.deleteIfExists(link); } catch (java.io.IOException ignored) {}
        java.nio.file.Files.createSymbolicLink(link, target.toPath());
    }

    /** vc248: spawn 上游 libbmoe-server.so（OpenAI /v1 + /health 直服，单进程）。 */
    /** vc249: Android libcore 的 java.lang.Process 没有 pid()（OpenJDK 9 方法，
     *  1216 真机 NoSuchMethodError 闪退实锤）→ 反射读实现类 pid 字段
     *  （桌面 OpenJDK 与 Android libcore 的 ProcessImpl 同为 int pid），取不到回 -1
     *  （-1 时 stop() 跳过兜底 kill，无害降级）。禁止再直呼 Process.pid()。 */
    static int processPid(Process p) {
        try {
            // vc262: JDK9+ 桌面 JVM 有公开 pid()（JDK25 上 pid 字段反射已被模块系统封死）；
            // Android 的 Process 无该方法 → 继续走字段反射。
            return ((Number) p.getClass().getMethod("pid").invoke(p)).intValue();
        } catch (Throwable ignored) {}
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return f.getInt(p);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** vc250: 上游 bmoe-server 拒绝无 Key 绑非 loopback（exit=2，真机实测实锤），
     *  且引擎 stderr 只落 files/bmoe-server.log（包不可 debug 读不到）→ spawn 前
     *  预检给明确人话。不静默裸绑放行（安全优先：对外开放必须显式配 Key）。 */
    static boolean publicNeedsKey(Cfg cfg) {
        return cfg.publicOn && (cfg.apiKey == null || cfg.apiKey.isEmpty());
    }

    private void startServer(final Cfg cfg, final Host host) {
        if (publicNeedsKey(cfg)) { // vc250: spawn 前拦截，不进引擎日志黑洞
            host.bmoeFailed("对外开放（0.0.0.0）必须配置本地服务Key：上游引擎拒绝无 Key 的全网卡绑定，"
                    + "且失败原因只在引擎日志里读不到——请在服务页 Key 框填入后重新启动");
            return;
        }
        running = true;
        final Context app = AppCtx.get();
        final String nativeDir = app.getApplicationInfo().nativeLibraryDir;
        java.util.List<String> logs = new java.util.ArrayList<>();
        final String distDir = linkServerClosureDir(app.getCacheDir(), nativeDir, logs);
        for (String l : logs) host.bmoeLog(l);
        if (distDir == null) {
            running = false;
            host.bmoeFailed("bmoe-server 闭包还原失败，见日志");
            return;
        }
        // vc248: exe 在 nativeLibraryDir 原地 exec（W^X 放行），NEEDED 由 dist 软链解析
        final String exe = nativeDir + "/libbmoe-server.so";
        final String[] argv = serverArgv(exe, cfg);
        final ProcessBuilder pb = new ProcessBuilder(argv);
        // vc248: cwd=distDir → ggml_backend_load_best 的 cwd 扫描只看到 sbm 别名农场
        pb.directory(new File(distDir));
        pb.environment().put("LD_LIBRARY_PATH", distDir);
        pb.environment().put("ADSP_LIBRARY_PATH", distDir + ";" + nativeDir
                + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/dsp/cdsp");
        // vc252: bmoe server 复用 llama 档的 htp-env 注入口（Download/npullm-htp-env.json
        // 平面 JSON → env putAll），免重打包调 GGML_HEXAGON_* 做诊断/回退。读失败忽略。
        try {
            File ov = new File("/storage/emulated/0/Download", "npullm-htp-env.json");
            if (ov.isFile()) {
                String ovS = new String(java.nio.file.Files.readAllBytes(ov.toPath()), "UTF-8").trim();
                if (!ovS.isEmpty()) {
                    org.json.JSONObject o = new org.json.JSONObject(ovS);
                    java.util.Iterator<String> it = o.keys();
                    StringBuilder applied = new StringBuilder();
                    while (it.hasNext()) {
                        String k = it.next();
                        String v = String.valueOf(o.opt(k));
                        pb.environment().put(k, v);
                        if (applied.length() > 0) applied.append(", ");
                        applied.append(k).append("=").append(v);
                    }
                    host.bmoeLog("[bmoe] htp-env overlay: " + applied);
                }
            }
        } catch (Throwable t) {
            host.bmoeLog("[bmoe] htp-env overlay 读取失败（忽略，按默认跑）: " + t);
        }
        // vc252: 引擎日志直落 Download（MANAGE_EXTERNAL_STORAGE 已授）——包内 files/
        // 非 debug 包读不到，vc251 崩案只拿到 exitCode=134 拿不到 ggml 原因行。
        // 试写探针通过才用 Download，否则回退 files/。redirectOutput 会截断重建。
        File logFile = new File("/storage/emulated/0/Download", "npullm-bmoe-server.log");
        boolean logExternal = false;
        try (java.io.FileOutputStream t = new java.io.FileOutputStream(logFile, true)) {
            t.write(' ');
            logExternal = true;
        } catch (Throwable ignored) {
        }
        if (!logExternal) logFile = new File(app.getFilesDir(), "bmoe-server.log");
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile);
        try {
            proc = pb.start();
            cliPid = processPid(proc); // vc249: Android libcore 无 Process.pid()（JDK9 方法）→ 反射
        } catch (Exception e) {
            running = false;
            host.bmoeFailed("bmoe-server 启动失败: " + e.getMessage());
            return;
        }
        host.bmoeLog("[cmd] " + joinArgvMasked(argv) + " (LD=" + distDir + ")");
        host.bmoeLog("[bmoe] engine=server · 引擎加载中（模型冷载可达数分钟）· 日志 " + logFile);

        final Process p = proc;
        healthThread = new Thread(() -> {
            final String url = "http://127.0.0.1:" + cfg.port + "/health";
            long deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
            boolean ok = false;
            String lastErr = "";
            while (running && System.currentTimeMillis() < deadline) {
                if (!p.isAlive()) {
                    host.bmoeFailed("server 进程退出 exitCode=" + safeExit(p));
                    return;
                }
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(1500);
                    c.setReadTimeout(1500);
                    int code = c.getResponseCode();
                    String body = readAll(c);
                    if (code == 200) {
                        boolean ready = true;
                        String snippet = body.length() > 200 ? body.substring(0, 200) + "…" : body;
                        try {
                            JSONObject j = new JSONObject(body);
                            if (j.has("ready")) ready = j.optBoolean("ready");
                        } catch (Exception ignored) {}
                        if (ready) {
                            host.bmoeLog("[bmoe] READY /health=" + snippet);
                            ok = true;
                            break;
                        }
                        host.bmoeLog("[bmoe] /health 200 loading: " + snippet);
                    }
                } catch (Exception e) {
                    lastErr = String.valueOf(e.getMessage());
                }
                try { Thread.sleep(1500); } catch (InterruptedException ie) { return; }
            }
            if (!running) return;
            if (!ok) {
                host.bmoeFailed("引擎加载超时（>" + (READY_TIMEOUT_MS / 60000) + " 分钟）"
                        + (lastErr.isEmpty() ? "" : " · " + lastErr));
                return;
            }
            host.bmoeReady("http://127.0.0.1:" + cfg.port);
            while (running) {
                try { Thread.sleep(3000); } catch (InterruptedException ie) { return; }
                if (!p.isAlive()) {
                    host.bmoeFailed("server 进程退出 exitCode=" + safeExit(p));
                    return;
                }
            }
        }, "bmoe-health");
        healthThread.start();
    }

    /** vc247: 日志脱敏——--api-key 的值以 sha256 前 8 位指纹替代，不落全量 key。 */
    static String joinArgvMasked(String[] argv) {
        StringBuilder sb = new StringBuilder();
        boolean prevKey = false;
        for (String a : argv) {
            if (sb.length() > 0) sb.append(' ');
            if (prevKey) {
                String fp = "";
                try {
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                    byte[] d = md.digest((a == null ? "" : a).getBytes(StandardCharsets.UTF_8));
                    for (int i = 0; i < 4; i++) fp += String.format("%02x", d[i]);
                } catch (Exception ignored) { fp = "?"; }
                sb.append("<key fp:").append(fp).append('>');
            } else {
                sb.append(a == null ? "" : a);
            }
            prevKey = "--api-key".equals(a);
        }
        return sb.toString();
    }

    private void startBridge(final Cfg cfg, final Host host) {
        running = true;
        final Context app = AppCtx.get();
        final String nativeDir = app.getApplicationInfo().nativeLibraryDir;
        // vc76 机制：闭包软链目录只暴露 lbm*/libbmoecli 前缀，避免 nativeLibraryDir
        // 里的 QTI vendor 库遮蔽系统命名空间。CLI 由此目录解析 NEEDED。
        final String libDir = BmoeSession.linkClosureDir(app.getCacheDir(), nativeDir);
        final String bridgeExe = nativeDir + "/libbmoehttp.so";

        // vc113/B: restore the lbm-named HTP skels to their real libggml-htp-v7x
        // names in cacheDir/bmoe-skels — the DSP loader finds skels ONLY through
        // ADSP_LIBRARY_PATH by file name, so the runtime name must be exact.
        // Prepend bmoe-skels; the llama.cpp-side skels stay in nativeDir untouched
        // (fastrpc searches directories in order, bmoe first = its own build wins;
        // llama.cpp NPU path never reads this env — BmoeServiceManager spawns
        // only the bmoe bridge). Process-scoped: no global pollution.
        String skelDir = "";
        try {
            File skDir = new File(app.getCacheDir(), "bmoe-skels");
            skDir.mkdirs();
            String[] skels = {"73", "75", "79", "81"};
            int restored = 0;
            for (String v : skels) {
                File src = new File(nativeDir, "lbmlibggml-htp-v" + v + ".so");
                File dst = new File(skDir, "libggml-htp-v" + v + ".so");
                if (!src.canRead()) continue;
                long want = src.lastModified();
                if (!dst.canRead() || dst.lastModified() != want) {
                    java.nio.file.Files.deleteIfExists(dst.toPath());
                    java.nio.file.Files.createSymbolicLink(dst.toPath(), src.toPath());
                }
                restored++;
            }
            if (restored > 0) skelDir = skDir.getPath() + ";";
        } catch (Throwable t) {
            host.bmoeLog("[bmoe-skels] 还原失败（NPU prefill 将退 CPU）: " + t);
        }

        final ProcessBuilder pb = new ProcessBuilder(bridgeExe);
        // vc118 批1（A17 热修）：syslib-stub 目录放 libc++.so / libdmabufheap.so
        // -> /system/lib64 的 symlink，置于 LD_LIBRARY_PATH 最前——A17 上捆绑旧库
        // 按 soname 遮蔽系统库（__hash_memory / 3 参 Alloc 悬空）→ CANNOT LINK；
        // 系统 lib 胜出即解。独立 try/catch：失败不阻断（缺哪条 symlink 就维持
        // 现状解析，S25 等旧系统零回归）。CLI 由 bridge spawn 时继承 env。
        String sysStubPath = null;
        try {
            File sysStub = new File(app.getCacheDir(), "syslib-stub");
            sysStubPath = sysStub.getPath(); // 先取路径再 ensure：部分成功也前置（缺失条目自然回落 libDir）
            java.util.List<String> sl = new java.util.ArrayList<>();
            // vc210：libc++.so 走能力门（系统库覆盖捆绑闭包的 C++ 符号才建链，
            // 否则退回捆绑全符号库；S23U/OneUI 上系统 libc++ 缺 basic_ifstream
            // vtable 会让 libhidlbase/libcdsprpc 断链）。libdmabufheap.so 仍无条件
            // 前置（A17 的 3 参 Alloc 需求，与本门无关）。
            int n = SysLibStubs.ensureGated(sysStub, "libc++.so", "/system/lib64",
                    new File(nativeDir, "libc++.so"),
                    SysLibStubs.closureLibs(new File(nativeDir), SysLibStubs.LIBCXX_CONSUMERS), sl);
            SysLibStubs.ensure(sysStub, new String[]{"libdmabufheap.so"}, "/system/lib64", sl);
            for (String line : sl) host.bmoeLog(line);
            if (n == 0) host.bmoeLog("[syslib-stub] bmoe 路径维持捆绑全符号 libc++（闭包符号优先）");
        } catch (Throwable t) {
            host.bmoeLog("[syslib-stub] bmoe 路径系统库 symlink 失败（维持现状解析，旧系统零回归）: " + t);
            sysStubPath = null;
        }
        pb.environment().put("LD_LIBRARY_PATH",
                sysStubPath == null ? libDir : sysStubPath + ":" + libDir); // bridge 自身不需要，但其 spawn 的 CLI 继承
        // vc113/B: bmoe skels first, then the llama.cpp adsp defaults —
        // process-scoped, does not touch other engines
        pb.environment().put("ADSP_LIBRARY_PATH", skelDir
                + nativeDir + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/dsp/cdsp");
        pb.environment().put("BMOE_CLI", nativeDir + "/libbmoecli.so");
        pb.environment().put("BMOE_MODEL", cfg.modelPath);
        pb.environment().put("BMOE_BRIDGE_HOST", cfg.publicOn ? "0.0.0.0" : "127.0.0.1");
        pb.environment().put("BMOE_BRIDGE_PORT", String.valueOf(cfg.port));
        pb.environment().put("BMOE_CTX", String.valueOf(cfg.ctx));
        pb.environment().put("BMOE_THREADS", String.valueOf(cfg.threads));
        pb.environment().put("BMOE_THINK", cfg.think ? "1" : "0");
        pb.environment().put("BMOE_CHATML", "1");
        pb.environment().put("BMOE_CLI_ARGS", CLI_ARGS_FIXED);
        // vc116: NPU-prefill env pair (HOSTBUF/OPPOLL) removed together with the
        // NPU prefill flag — CPU prefill establishes no HTP session.
        pb.environment().put("BMOE_STALL_CEILING_S", ENV_STALL_WALL); // vc109: 180 默认 cancel 2.5K+ tok prefill
        pb.environment().put("BMOE_TOTAL_CEILING_S", ENV_TOTAL_WALL); // vc109: 600 默认同死区
        if (cfg.apiKey != null && !cfg.apiKey.isEmpty()) {
            pb.environment().put("BMOE_API_KEY", cfg.apiKey);   // 进程 env，永不过 WebView
        }
        final File logFile = new File(app.getFilesDir(), "bmoe-bridge.log");
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile);

        try {
            proc = pb.start();
        } catch (Exception e) {
            running = false;
            host.bmoeFailed("bridge 启动失败: " + e.getMessage());
            return;
        }
        host.bmoeLog("[cmd] " + bridgeExe + "  (env: port=" + cfg.port + " ctx=" + cfg.ctx
                + " threads=" + cfg.threads + " think=" + (cfg.think ? 1 : 0)
                + " host=" + (cfg.publicOn ? "0.0.0.0" : "127.0.0.1")
                + " auth=" + (cfg.apiKey != null && !cfg.apiKey.isEmpty() ? "on" : "off")
                + " walls=" + ENV_STALL_WALL + "/" + ENV_TOTAL_WALL + ")");
        host.bmoeLog("[bmoe] 引擎加载中（15G 级模型冷载可达数分钟）· 日志 " + logFile);

        final Process p = proc;
        healthThread = new Thread(() -> {
            final String url = "http://127.0.0.1:" + cfg.port + "/health";
            long deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
            boolean ok = false;
            String lastErr = "";
            while (running && System.currentTimeMillis() < deadline) {
                if (!p.isAlive()) {
                    host.bmoeFailed("bridge 进程退出 exitCode=" + safeExit(p));
                    return;
                }
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(1500);
                    c.setReadTimeout(1500);
                    int code = c.getResponseCode();
                    String body = readAll(c);
                    if (code == 200 && body.length() > 0) {
                        JSONObject j = new JSONObject(body);
                        int pid = j.optInt("cli_pid", -1);
                        if (pid > 0) cliPid = pid;
                        if (j.optBoolean("ready")) {
                            JSONObject eng = j.optJSONObject("engine");
                            host.bmoeLog("[bmoe] READY arch=" + (eng == null ? "?" : eng.optString("arch", "?"))
                                    + " load=" + (eng == null ? "?" : eng.optString("load_s", "?")) + "s"
                                    + " cli_pid=" + pid);
                            ok = true;
                            break;
                        }
                    }
                } catch (Exception e) {
                    lastErr = String.valueOf(e.getMessage());
                }
                try { Thread.sleep(1500); } catch (InterruptedException ie) { return; }
            }
            if (!running) return;
            if (!ok) {
                host.bmoeFailed("引擎加载超时（>" + (READY_TIMEOUT_MS / 60000) + " 分钟）" + (lastErr.isEmpty() ? "" : " · " + lastErr));
                return;
            }
            host.bmoeReady("http://127.0.0.1:" + cfg.port);
            // 就绪后转入存活监视：bridge 意外退出 → 状态回落 ERROR
            while (running) {
                try { Thread.sleep(3000); } catch (InterruptedException ie) { return; }
                if (!p.isAlive()) {
                    host.bmoeFailed("bridge 进程退出 exitCode=" + safeExit(p));
                    return;
                }
            }
        }, "bmoe-health");
        healthThread.start();
    }

    synchronized void stop() {
        running = false;
        Thread h = healthThread;
        if (h != null) h.interrupt();
        final Process p = proc;
        proc = null;
        final int stalePid = cliPid;
        cliPid = -1;
        if (p != null) {
            p.destroy(); // SIGTERM：bridge 无 handler，直接退出；CLI 由 PDEATHSIG 带走
            new Thread(() -> {
                try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
                if (p.isAlive()) p.destroyForcibly();
            }, "bmoe-stop").start();
        }
        if (stalePid > 0) {
            try { android.os.Process.killProcess(stalePid); } catch (Throwable ignored) {}
        }
    }

    private static int safeExit(Process p) {
        try { return p.exitValue(); } catch (IllegalThreadStateException e) { return -1; }
    }

    private static String readAll(HttpURLConnection c) {
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    c.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
