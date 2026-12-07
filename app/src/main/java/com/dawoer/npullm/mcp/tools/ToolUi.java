package com.dawoer.npullm.mcp.tools;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

import com.dawoer.npullm.mcp.McpParamCheck;
import com.dawoer.npullm.mcp.McpResult;
import com.dawoer.npullm.mcp.McpScope;
import com.dawoer.npullm.mcp.McpToolDef;
import com.dawoer.npullm.mcp.McpTrace;
import com.dawoer.npullm.mcp.shell.McpShellLogic;
import com.dawoer.npullm.mcp.shell.ShellClient;
import com.dawoer.npullm.mcp.ui.McpTypeLogic;
import com.dawoer.npullm.mcp.ui.McpUiLogic;

import org.json.JSONObject;

/**
 * vc184（S4 GUI）L3 工具三件套：ui_dump / ui_tap / ui_swipe。
 *
 * 路线（1118-1120 定稿）：**uiautomator dump 优先，截图降为兜底**。
 *   - 序号优先：dump 只把「序号 + 标签」给模型，坐标留在手机侧快照里，tap 查表。
 *   - 一次 dump 对应一次动作：tap/swipe 执行完立刻重新 dump，把新屏面一起返回（省一次往返）。
 *   - 动作后 diff 校验：新旧屏面签名不同 = 动作生效；相同 = 视为没点动（由模型决定重观察或换目标）。
 *
 * vc193 修正（真机实测后）：**「坐标永不出手机」对自绘 UI 等于「不能操作」**——什么值得买这类
 * 应用的顶部搜索框不在无障碍树里（dump 只剩广告位与底部 tab），序号路线无从下手。因此新增
 * 坐标三件套 ui_tap_xy / ui_swipe_xy / ui_back：
 *   - 序号路线仍是默认（稳、可校验）；坐标只在 dump 拿不到目标时用
 *   - 坐标必须来自「截图 + 定位」的结果（screen_capture → 看图给出点的位置），不许凭空猜
 *   - 护栏同 ui_tap：scope ui_control 关闭时全部不可见；黑名单、息屏/锁屏、屏内越界一律拒
 *   - 连续两次「点了没变化」即熔断（返回 stop=true），逼模型回到截图重定位，防坐标盲试死循环
 *
 * 护栏（不可退让）：
 *   - scope `ui_control` 默认关：关闭时三个工具**根本不进 tools/list**（等价「这次会话不许操作界面」）
 *   - 应用黑名单：社交/电商/金融类一概拒绝（不做超级 App 的写操作）
 *   - 息屏 / 锁屏直接拒（远程点黑屏是纯事故）
 *   - 快照 30 秒过期 + 前台应用变更即失效（防拿旧坐标点错）
 *
 * 真机事实（S25 A16 实测）：uiautomator dump --compressed 稳定 2.0-2.4s（独立 JVM 进程启动开销，
 * 与界面复杂度无关），静止界面连续 dump 的 md5 完全相同 → 签名比较可用于 diff 校验；
 * /dev/tty 不可用，必须写文件再 cat。
 */
public final class ToolUi {

    private static final String BIN_SH = "/system/bin/sh";
    private static final String BIN_INPUT = "/system/bin/input";
    private static final String BIN_WM = "/system/bin/wm";
    /** vc194：自绘界面的节点数特征值（仅作注释与排查参考；**不作为是否采样像素的判据**，见 prePixelSig）。 */
    private static final int SELF_DRAWN_NODE_LIMIT = 8;
    private static final String DUMP_PATH = "/data/local/tmp/po_ui_dump.xml";

    private ToolUi() {}

    /** 最近一次 dump 的屏面（:mcp 单进程，静态即可）。 */
    private static volatile McpUiLogic.Dump last;
    private static volatile long lastAt;
    /** vc195：最近一次 dump 的「窗口≠屏幕」说明（null = 普通全屏窗口）。 */
    private static volatile String lastWindowNote;

    // ------------------------------------------------------------------ 工具定义

    public static McpToolDef defDump(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("max_nodes", McpParamCheck.schemaInteger("最多返回多少个可点节点（默认 15）", 5, 80, 15));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "ui_dump",
                "查看当前屏幕可点元素",
                "读取手机当前屏幕，返回可点击元素的编号列表（序号 + 文字标签 + 类型）。"
                        + "拿到列表后用 ui_tap(index) 点击（最稳，优先用这条）。"
                        + "列表为空或没有目标（自绘界面/WebView）时才改用 screen_capture 截图 + ui_tap_xy 按坐标点。"
                        + "第一次看某个界面、或上一步动作没生效时调用它。"
                        + "微信/支付宝/银行等应用会被拒绝；Flutter/游戏/自绘界面可能返回空列表（无节点树）。"
                        + "返回体带 window_note 表示当前是弹层/对话框窗口（dump 窗口尺寸≠屏幕尺寸），"
                        + "此时截图坐标与窗口坐标可能差一个状态栏高度，务必优先用序号点击。",
                McpParamCheck.objectSchema(props, null),
                McpToolDef.LEVEL_READ,
                new Dumper(ctx, trace),
                true,
                new UiGate(ctx));
    }

    public static McpToolDef defTap(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("index", McpParamCheck.schemaInteger("上一次 ui_dump 返回的节点序号（必填）", 0, 200, 0));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "ui_tap",
                "点击屏幕元素（按序号）",
                "点击上一次 ui_dump 返回的编号对应元素。执行后自动重新读取屏幕并返回新屏面，"
                        + "changed=false 表示界面没有变化（可能没点中，或点了无反应的区域）。"
                        + "快照超过 30 秒或前台应用已变更时必须重新 ui_dump。",
                McpParamCheck.objectSchema(props, new String[]{"index"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new Tapper(ctx, trace),
                true,
                new UiGate(ctx));
    }

    public static McpToolDef defSwipe(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("direction", McpParamCheck.schemaString("划动方向：up / down / left / right（必填）。up=内容向下滚动（看后面）"));
            props.put("amount", McpParamCheck.schemaInteger("滑动幅度，屏幕尺寸的百分比（默认 60，范围 15-90）", 15, 90, 60));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "ui_swipe",
                "滑动屏幕",
                "在屏幕中央按方向滑动，用于翻页/滚列表/切换卡片。执行后自动重新读取屏幕并返回新屏面。"
                        + "direction=up 表示手指向上滑（内容向下滚动，看到后面的内容）。",
                McpParamCheck.objectSchema(props, new String[]{"direction"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new Swiper(ctx, trace),
                true,
                new UiGate(ctx));
    }

    /**
     * vc193：坐标点击。序号路线拿不到目标时（自绘界面 / WebView / Canvas）的唯一出路。
     * 坐标必须来自截图定位；不校验「来源」但会记录到 trace，且两次无变化即熔断。
     */
    public static McpToolDef defTapXy(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("x", McpParamCheck.schemaInteger("横坐标（像素，0 到屏幕宽-1）。必须来自 screen_capture 截图的定位", 0, 20000, 0));
            props.put("y", McpParamCheck.schemaInteger("纵坐标（像素，0 到屏幕高-1）。必须来自 screen_capture 截图的定位", 0, 20000, 0));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "ui_tap_xy",
                "按坐标点击屏幕",
                "点击屏幕上的一个像素坐标。**只在 ui_dump 返回空列表或没有目标元素时使用**（自绘界面/WebView/游戏）。"
                        + "坐标必须是「先 screen_capture 截图、看图确定目标位置」得到的，不要在没截图的情况下猜坐标。"
                        + "执行后自动重新读取屏幕并返回 changed；连续两次 changed=false 会返回 stop=true，"
                        + "此时必须重新截图定位，不要再按原坐标重试。",
                McpParamCheck.objectSchema(props, new String[]{"x", "y"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new TapXy(ctx, trace),
                true,
                new UiGate(ctx));
    }

    /** vc193：坐标滑动（在指定区域内滚列表，比 ui_swipe 的「屏幕中央」更精确）。 */
    public static McpToolDef defSwipeXy(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("x1", McpParamCheck.schemaInteger("起点横坐标（像素）", 0, 20000, 0));
            props.put("y1", McpParamCheck.schemaInteger("起点纵坐标（像素）", 0, 20000, 0));
            props.put("x2", McpParamCheck.schemaInteger("终点横坐标（像素）", 0, 20000, 0));
            props.put("y2", McpParamCheck.schemaInteger("终点纵坐标（像素）", 0, 20000, 0));
            props.put("duration", McpParamCheck.schemaInteger("滑动耗时毫秒（默认 300，范围 50-3000；慢一点更像人手）", 50, 3000, 300));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "ui_swipe_xy",
                "按坐标滑动屏幕",
                "从 (x1,y1) 滑到 (x2,y2)，用于在指定区域翻页/滚列表（ui_swipe 只会在屏幕中央滑）。"
                        + "手指向上滑（y1 > y2）= 内容向下滚动、看到后面内容。坐标同样应来自截图定位。"
                        + "执行后自动重新读取屏幕并返回 changed。",
                McpParamCheck.objectSchema(props, new String[]{"x1", "y1", "x2", "y2"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new SwipeXy(ctx, trace),
                true,
                new UiGate(ctx));
    }

    /** vc193：返回键。比坐标更好用的逃生门（关弹窗、退二级页）。 */
    public static McpToolDef defBack(Context ctx, McpTrace trace) {
        return new McpToolDef(
                "ui_back",
                "按系统返回键",
                "按一次系统返回键（KEYCODE_BACK）。用于关掉弹窗/对话框、退回上一级页面。"
                        + "根页面按返回会退到桌面，所以操作前先确认当前在哪一层。执行后自动重新读取屏幕并返回 changed。",
                McpParamCheck.objectSchema(new JSONObject(), null),
                McpToolDef.LEVEL_REVERSIBLE,
                new Backer(ctx, trace),
                true,
                new UiGate(ctx));
    }

    public static McpToolDef defType(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("text", McpParamCheck.schemaString(
                    "要输入的文字（≤" + McpTypeLogic.MAX_TEXT + " 字；中文/emoji 必须用本工具）"));
            props.put("index", McpParamCheck.schemaInteger(
                    "可选：先点击上一次 ui_dump 的这个序号（通常是输入框），再输入", 0, 200, -1));
            props.put("submit", McpParamCheck.schemaBool("输入后按回车（默认 false）", false));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "ui_type",
                "往输入框输入文字",
                "把文字输入到当前获得焦点的输入框；给 index 会先点击该元素再输入。"
                        + "中文/emoji 走剪贴板粘贴（Android 的 input text 只支持 ASCII），所以这是中文输入的唯一可靠路径；"
                        + "纯 ASCII 直接走 input text。执行后重新读取屏幕，verified=true 表示屏幕上确实出现了输入内容。"
                        + "密码框内容会被系统打码，因此 verified 恒为 false，不是失败。",
                McpParamCheck.objectSchema(props, new String[]{"text"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new Typer(ctx, trace),
                true,
                new UiGate(ctx));
    }

    // ------------------------------------------------------------------ 闸门

    /** Shizuku ready + scope 显式开通，二者同时满足才露出来。 */
    static final class UiGate implements McpToolDef.Gate {
        private final Context ctx;

        UiGate(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public boolean open() {
            return ShellClient.ready(ctx) && McpScope.enabled(ctx, McpScope.UI);
        }
    }

    // ------------------------------------------------------------------ 执行器

    static final class Dumper implements McpToolDef.Executor {
        private final Context ctx;
        private final McpTrace trace;

        Dumper(Context ctx, McpTrace trace) {
            this.ctx = ctx.getApplicationContext();
            this.trace = trace;
        }

        @Override
        public McpResult exec(JSONObject args) {
            int max = args == null ? 15 : args.optInt("max_nodes", 15);
            return observe(ctx, trace, max, "ui_dump");
        }
    }

    static final class Tapper implements McpToolDef.Executor {
        private final Context ctx;
        private final McpTrace trace;

        Tapper(Context ctx, McpTrace trace) {
            this.ctx = ctx.getApplicationContext();
            this.trace = trace;
        }

        @Override
        public McpResult exec(JSONObject args) {
            int idx = args == null ? -1 : args.optInt("index", -1);
            if (idx < 0) return McpResult.error("INVALID_ARGUMENT", "index 必须 >= 0");

            McpUiLogic.Dump s = last;
            long at = lastAt;
            if (s == null || s.nodes.isEmpty()) {
                return McpResult.error("INVALID_ARGUMENT", "还没有屏面快照：先调用 ui_dump 看当前界面");
            }
            long age = System.currentTimeMillis() - at;
            if (age > McpUiLogic.SNAPSHOT_TTL_MS) {
                return McpResult.error("STALE", "屏面快照已过期（" + (age / 1000) + " 秒前），请重新调用 ui_dump");
            }
            if (idx >= s.nodes.size()) {
                return McpResult.error("INVALID_ARGUMENT", "序号越界：当前快照只有 " + s.nodes.size() + " 个可点节点（0-" + (s.nodes.size() - 1) + "）");
            }
            String blocked = precheck(ctx);
            if (blocked != null) return McpResult.error("NOT_AVAILABLE", blocked);
            if (McpUiLogic.blockedPkg(s.pkg)) {
                return McpResult.error("BLOCKED", McpUiLogic.blockReason(s.pkg));
            }
            String cur = currentPkg(ctx);
            if (cur.length() > 0 && s.pkg.length() > 0 && !cur.equals(s.pkg)) {
                return McpResult.error("STALE", "前台应用已从 " + s.pkg + " 变成 " + cur + "，请重新 ui_dump");
            }

            McpUiLogic.Node n = s.nodes.get(idx);
            String oldSig = s.signature();
            String preSig = prePixelSig(ctx);

            ShellClient.Res r = ShellClient.run(ctx, BIN_INPUT, "tap",
                    String.valueOf(n.cx()), String.valueOf(n.cy()));
            if (r == null) {
                return McpResult.error("NOT_AVAILABLE", ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
            }

            JSONObject o = new JSONObject();
            try {
                JSONObject t = new JSONObject();
                t.put("index", idx);
                t.put("label", n.label);
                t.put("class", McpUiLogic.shortClass(n.cls));
                o.put("tapped", t);
            } catch (Exception ignored) { }

            // 动作后立即重观察（一次 capture 对应一次动作）
            McpResult after = observe(ctx, trace, McpUiLogic.MAX_NODES_DEFAULT, "ui_tap#" + idx);
            if (after.isError) {
                try { o.put("changed", (Object) null); o.put("note", "点击已发出，但重新读取屏幕失败，请再 ui_dump"); } catch (Exception ignored) { }
                return McpResult.json(o);
            }
            try {
                McpUiLogic.Dump now = last;
                o.put("changed", mergeChanged(o, now != null && !oldSig.equals(now.signature()), pixelChanged(ctx, preSig)));
            } catch (Exception ignored) { }
            return appendScreen(o);
        }
    }

    static final class Swiper implements McpToolDef.Executor {
        private final Context ctx;
        private final McpTrace trace;

        Swiper(Context ctx, McpTrace trace) {
            this.ctx = ctx.getApplicationContext();
            this.trace = trace;
        }

        @Override
        public McpResult exec(JSONObject args) {
            String dir = args == null ? "" : args.optString("direction", "").trim();
            if (!McpUiLogic.validDir(dir)) {
                return McpResult.error("INVALID_ARGUMENT", "direction 只能是 up / down / left / right");
            }
            int amount = args.optInt("amount", 60);
            String blocked = precheck(ctx);
            if (blocked != null) return McpResult.error("NOT_AVAILABLE", blocked);

            McpUiLogic.Dump s = last;
            int w = s == null ? 0 : s.w;
            int h = s == null ? 0 : s.h;
            if (w <= 0 || h <= 0) {
                int[] wh = screenSize(ctx);
                if (wh != null) { w = wh[0]; h = wh[1]; }
            }
            if (w <= 0 || h <= 0) {
                return McpResult.error("INTERNAL", "拿不到屏幕尺寸（先 ui_dump 一次或检查 wm size）");
            }
            if (s != null && McpUiLogic.blockedPkg(s.pkg)) {
                return McpResult.error("BLOCKED", McpUiLogic.blockReason(s.pkg));
            }
            int[] pts = McpUiLogic.swipePoints(dir, amount / 100.0, w, h);
            if (pts == null) return McpResult.error("INTERNAL", "滑动坐标计算失败");

            String oldSig = s == null ? "" : s.signature();
            String preSig = prePixelSig(ctx);
            ShellClient.Res r = ShellClient.run(ctx, BIN_INPUT, "swipe",
                    String.valueOf(pts[0]), String.valueOf(pts[1]),
                    String.valueOf(pts[2]), String.valueOf(pts[3]), "300");
            if (r == null) {
                return McpResult.error("NOT_AVAILABLE", ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
            }

            JSONObject o = new JSONObject();
            try {
                o.put("direction", dir);
                o.put("amount", amount);
            } catch (Exception ignored) { }
            McpResult after = observe(ctx, trace, McpUiLogic.MAX_NODES_DEFAULT, "ui_swipe " + dir);
            if (after.isError) return appendScreen(o);
            try {
                McpUiLogic.Dump now = last;
                o.put("changed", mergeChanged(o, oldSig.length() == 0 || (now != null && !oldSig.equals(now.signature())), pixelChanged(ctx, preSig)));
            } catch (Exception ignored) { }
            return appendScreen(o);
        }
    }

    /** vc193：坐标三件套共用的屏幕尺寸（= 输入坐标的合法域）。 */
    static int[] screenSizeFor(Context ctx) {
        McpUiLogic.Dump s = last;
        int[] win = (s != null && s.w > 0 && s.h > 0) ? new int[]{s.w, s.h} : null;
        return boundsFor(screenSize(ctx), win);
    }

    /**
     * vc195：坐标合法域 = 屏幕尺寸与 dump 窗口尺寸的较大者（纯函数，无 Context，可单测）。
     *
     * 弹层/对话框窗口的 dump 尺寸小于物理屏（真机实测：什么值得买筛选面板 1080x2295，
     * 屏幕 1080x2340，差的正是状态栏高度）。`input tap` 用的永远是屏幕坐标系，
     * 所以越界校验必须以屏幕为准；用窗口尺寸当上限会把 y∈(2295,2340) 的合法坐标判成越界。
     * 窗口不会大于屏 → 取 max 在正常情况下就等于屏幕尺寸；屏幕尺寸拿不到时才退回窗口尺寸。
     */
    public static int[] boundsFor(int[] screen, int[] win) {
        boolean p = screen != null && screen.length >= 2 && screen[0] > 0 && screen[1] > 0;
        boolean w = win != null && win.length >= 2 && win[0] > 0 && win[1] > 0;
        if (!p) return w ? new int[]{win[0], win[1]} : null;
        if (!w) return new int[]{screen[0], screen[1]};
        return new int[]{Math.max(screen[0], win[0]), Math.max(screen[1], win[1])};
    }

    /**
     * vc195：弹层/对话框窗口检测 —— 只说事实，不猜偏移方向。
     *
     * 后果有两件：①截图是全屏坐标系、dump bounds 是窗口坐标系，从截图肉眼估出的坐标
     * 会整体差一个状态栏高度；②越界校验若用窗口尺寸会误判（见 boundsFor）。
     * 所以这里做两件事：把差异说出来（返回体 window_note），并在动作没生效时指路（改走序号）。
     */
    static String windowGap(int w, int h, Context ctx) {
        if (w <= 0 || h <= 0) return null;
        return popupNote(new int[]{w, h}, screenSize(ctx));
    }

    /** vc195：windowGap 的纯函数内核（同样可单测）。 */
    public static String popupNote(int[] win, int[] screen) {
        if (win == null || screen == null || win.length < 2 || screen.length < 2) return null;
        if (win[0] <= 0 || win[1] <= 0) return null;
        if (screen[0] == win[0] && screen[1] == win[1]) return null;
        int dy = screen[1] - win[1];
        return "当前是弹层/对话框窗口（dump 窗口 " + win[0] + "x" + win[1] + "，屏幕 " + screen[0] + "x" + screen[1]
                + (dy > 0 ? "，高度差 " + dy + "px" : "") + "）：截图是全屏坐标系、序号是窗口坐标系，"
                + "两者可能相差一个状态栏高度。优先用 ui_dump 的序号 + ui_tap；"
                + "必须按坐标点时先点一次看 changed，不要拿截图目测值硬试。";
    }

    /**
     * vc194：像素证据前置采样 —— **每次都拍，不再按节点数猜**。
     *
     * 首版按「节点数 >= 8 就以为是原生界面、跳过截图」省成本，真机上被证明是错的：
     * 什么值得买搜索页 dump 有 11 个节点（搜索框 + 广告位 + 底部 tab），但 chip/tab 全是
     * 自绘，点「最新」时节点树一字不变 → changed=false → 熔断 stop=true，把成功报成没点动。
     * 节点多≠节点全，这个判据没法救。现在代价改为固定 +1 次 screencap（~350-500ms，
     * 相比 ui_dump 的 2s 是零头），换来 changed 在任何界面上都说真话。
     */
    static String prePixelSig(Context ctx) {
        try {
            return ToolScreen.screenSig(ctx);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 动作后的像素比对：null = 没有像素证据（原生界面 / 截图失败），绝不冒充「没变化」。 */
    static Boolean pixelChanged(Context ctx, String pre) {
        if (pre == null) return null;
        try {
            String post = ToolScreen.screenSig(ctx);
            if (post == null) return null;
            return Boolean.valueOf(!pre.equals(post));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 合并「节点树证据」与「像素证据」，并把用了哪种写进返回体（不猜、不静默）。 */
    static boolean mergeChanged(JSONObject o, boolean treeChanged, Boolean px) throws Exception {
        if (treeChanged) {
            o.put("evidence", "tree");
            return true;
        }
        if (px != null) {
            o.put("evidence", "pixels");
            return px.booleanValue();
        }
        o.put("evidence", "tree");
        return false;
    }

    /** vc193：连续「无变化」计数——坐标盲试的熔断器（跨工具共享，成功一次即清零）。 */
    private static volatile int noChange;

    private static void markChange(JSONObject o, boolean changed) throws Exception {
        o.put("changed", changed);
        if (changed) {
            noChange = 0;
            return;
        }
        noChange++;
        if (noChange >= 2) {
            o.put("stop", true);
            o.put("hint", "连续 " + noChange + " 次界面没有变化（节点树与像素比对都没变）：不要再按原坐标重试，"
                    + "先用 screen_capture 重新截图定位目标");
        }
    }

    /** vc193：坐标点击。护栏与 ui_tap 同级，只是目标来自坐标而不是快照序号。 */
    static final class TapXy implements McpToolDef.Executor {
        private final Context ctx;
        private final McpTrace trace;

        TapXy(Context ctx, McpTrace trace) {
            this.ctx = ctx.getApplicationContext();
            this.trace = trace;
        }

        @Override
        public McpResult exec(JSONObject args) {
            int x = args == null ? -1 : args.optInt("x", -1);
            int y = args == null ? -1 : args.optInt("y", -1);
            if (x < 0 || y < 0) return McpResult.error("INVALID_ARGUMENT", "x / y 必须 >= 0");

            String blocked = precheck(ctx);
            if (blocked != null) return McpResult.error("NOT_AVAILABLE", blocked);
            String cur = currentPkg(ctx);
            if (McpUiLogic.blockedPkg(cur)) {
                return McpResult.error("BLOCKED", McpUiLogic.blockReason(cur));
            }
            int[] wh = screenSizeFor(ctx);
            if (wh == null) return McpResult.error("INTERNAL", "拿不到屏幕尺寸（wm size 失败），先 ui_dump 一次");
            if (x >= wh[0] || y >= wh[1]) {
                return McpResult.error("INVALID_ARGUMENT",
                        "坐标越界：屏幕 " + wh[0] + "x" + wh[1] + "，要求 0<=x<" + wh[0] + "、0<=y<" + wh[1]);
            }

            String oldSig = last == null ? "" : last.signature();
            String preSig = prePixelSig(ctx);
            if (trace != null) trace.proto("ui_tap_xy " + x + "," + y + " @" + clip(cur, 60));
            ShellClient.Res r = ShellClient.run(ctx, BIN_INPUT, "tap", String.valueOf(x), String.valueOf(y));
            if (r == null) {
                return McpResult.error("NOT_AVAILABLE", ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
            }

            JSONObject o = new JSONObject();
            try {
                JSONObject t = new JSONObject();
                t.put("x", x);
                t.put("y", y);
                o.put("tapped", t);
            } catch (Exception ignored) { }

            McpResult after = observe(ctx, trace, McpUiLogic.MAX_NODES_DEFAULT, "ui_tap_xy#done");
            if (after.isError) {
                try {
                    o.put("changed", (Object) null);
                    o.put("note", "点击已发出，但重新读取屏幕失败，请先 screen_capture 看一眼");
                } catch (Exception ignored) { }
                return McpResult.json(o);
            }
            try {
                McpUiLogic.Dump now = last;
                boolean changed = mergeChanged(o, now != null && !oldSig.equals(now.signature()), pixelChanged(ctx, preSig));
                markChange(o, changed);
                // vc195：弹层窗口里「按坐标点了没反应」是高发场景 —— 明确指向序号路线
                if (!changed && lastWindowNote != null
                        && "pixels".equals(o.optString("evidence", ""))
                        && o.optString("hint", "").length() == 0) {
                    o.put("hint", "此界面是弹层窗口，坐标可能整体偏一个状态栏高度：改用 ui_dump + ui_tap 序号"
                            + "（序号给的是 dump 窗口内的规则坐标，不经截图换算）");
                }
            } catch (Exception ignored) { }
            return appendScreen(o);
        }
    }

    /** vc193：坐标滑动。 */
    static final class SwipeXy implements McpToolDef.Executor {
        private final Context ctx;
        private final McpTrace trace;

        SwipeXy(Context ctx, McpTrace trace) {
            this.ctx = ctx.getApplicationContext();
            this.trace = trace;
        }

        @Override
        public McpResult exec(JSONObject args) {
            int x1 = args == null ? -1 : args.optInt("x1", -1);
            int y1 = args == null ? -1 : args.optInt("y1", -1);
            int x2 = args == null ? -1 : args.optInt("x2", -1);
            int y2 = args == null ? -1 : args.optInt("y2", -1);
            if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
                return McpResult.error("INVALID_ARGUMENT", "x1/y1/x2/y2 必须 >= 0");
            }
            int dur = args.optInt("duration", 300);
            if (dur < 50) dur = 50;
            if (dur > 3000) dur = 3000;

            String blocked = precheck(ctx);
            if (blocked != null) return McpResult.error("NOT_AVAILABLE", blocked);
            String cur = currentPkg(ctx);
            if (McpUiLogic.blockedPkg(cur)) {
                return McpResult.error("BLOCKED", McpUiLogic.blockReason(cur));
            }
            int[] wh = screenSizeFor(ctx);
            if (wh == null) return McpResult.error("INTERNAL", "拿不到屏幕尺寸（wm size 失败），先 ui_dump 一次");
            if (x1 >= wh[0] || x2 >= wh[0] || y1 >= wh[1] || y2 >= wh[1]) {
                return McpResult.error("INVALID_ARGUMENT", "坐标越界：屏幕 " + wh[0] + "x" + wh[1]);
            }

            String oldSig = last == null ? "" : last.signature();
            String preSig = prePixelSig(ctx);
            if (trace != null) trace.proto("ui_swipe_xy " + x1 + "," + y1 + "->" + x2 + "," + y2);
            ShellClient.Res r = ShellClient.run(ctx, BIN_INPUT, "swipe",
                    String.valueOf(x1), String.valueOf(y1),
                    String.valueOf(x2), String.valueOf(y2), String.valueOf(dur));
            if (r == null) {
                return McpResult.error("NOT_AVAILABLE", ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
            }

            JSONObject o = new JSONObject();
            try {
                o.put("swiped", x1 + "," + y1 + "->" + x2 + "," + y2);
                o.put("duration_ms", dur);
            } catch (Exception ignored) { }
            McpResult after = observe(ctx, trace, McpUiLogic.MAX_NODES_DEFAULT, "ui_swipe_xy#done");
            if (after.isError) return appendScreen(o);
            try {
                McpUiLogic.Dump now = last;
                markChange(o, mergeChanged(o, oldSig.length() == 0 || (now != null && !oldSig.equals(now.signature())), pixelChanged(ctx, preSig)));
            } catch (Exception ignored) { }
            return appendScreen(o);
        }
    }

    /** vc193：系统返回键（关弹窗/退二级页的逃生门）。 */
    static final class Backer implements McpToolDef.Executor {
        private final Context ctx;
        private final McpTrace trace;

        Backer(Context ctx, McpTrace trace) {
            this.ctx = ctx.getApplicationContext();
            this.trace = trace;
        }

        @Override
        public McpResult exec(JSONObject args) {
            String blocked = precheck(ctx);
            if (blocked != null) return McpResult.error("NOT_AVAILABLE", blocked);
            String cur = currentPkg(ctx);
            if (McpUiLogic.blockedPkg(cur)) {
                return McpResult.error("BLOCKED", McpUiLogic.blockReason(cur));
            }
            String oldSig = last == null ? "" : last.signature();
            String preSig = prePixelSig(ctx);
            if (trace != null) trace.proto("ui_back @" + clip(cur, 60));
            ShellClient.Res r = ShellClient.run(ctx, BIN_INPUT, "keyevent", "4");
            if (r == null) {
                return McpResult.error("NOT_AVAILABLE", ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
            }

            JSONObject o = new JSONObject();
            try { o.put("key", "back"); } catch (Exception ignored) { }
            McpResult after = observe(ctx, trace, McpUiLogic.MAX_NODES_DEFAULT, "ui_back#done");
            if (after.isError) return appendScreen(o);
            try {
                McpUiLogic.Dump now = last;
                markChange(o, mergeChanged(o, oldSig.length() == 0 || (now != null && !oldSig.equals(now.signature())), pixelChanged(ctx, preSig)));
                String after2 = currentPkg(ctx);
                o.put("package", after2);
            } catch (Exception ignored) { }
            return appendScreen(o);
        }
    }

    /**
     * vc191：文本输入。ASCII 走 `input text`（空格转 %s），含非 ASCII 走「写剪贴板 + 粘贴键」。
     * 判定只认屏面读回：`verified=true` 意味着屏幕上确实出现了输入内容的前几个字符。
     * 密码框会被系统打码 → 只能报 verified=false，工具不因此判失败（那是正常的）。
     */
    static final class Typer implements McpToolDef.Executor {
        private final Context ctx;
        private final McpTrace trace;

        Typer(Context ctx, McpTrace trace) {
            this.ctx = ctx.getApplicationContext();
            this.trace = trace;
        }

        @Override
        public McpResult exec(JSONObject args) {
            String text = args == null ? null : args.optString("text", null);
            if (text == null) return McpResult.error("INVALID_ARGUMENT", "缺少 text");
            if (text.length() == 0) return McpResult.error("INVALID_ARGUMENT", "text 不能为空");
            if (text.length() > McpTypeLogic.MAX_TEXT) {
                return McpResult.error("INVALID_ARGUMENT", "text 过长（上限 " + McpTypeLogic.MAX_TEXT + " 字）");
            }
            int idx = args.optInt("index", -1);
            boolean submit = args.optBoolean("submit", false);

            String blocked = precheck(ctx);
            if (blocked != null) return McpResult.error("NOT_AVAILABLE", blocked);

            String cur = currentPkg(ctx);
            if (McpUiLogic.blockedPkg(cur)) {
                return McpResult.error("BLOCKED", McpUiLogic.blockReason(cur));
            }

            JSONObject o = new JSONObject();

            // 可选：先点目标输入框（沿用快照护栏，坐标不出手机）
            if (idx >= 0) {
                McpUiLogic.Dump s = last;
                if (s == null || s.nodes.isEmpty()) {
                    return McpResult.error("INVALID_ARGUMENT",
                            "还没有屏面快照：先 ui_dump，或去掉 index 直接输入到当前焦点");
                }
                long age = System.currentTimeMillis() - lastAt;
                if (age > McpUiLogic.SNAPSHOT_TTL_MS) {
                    return McpResult.error("STALE", "屏面快照已过期（" + (age / 1000) + " 秒前），请重新 ui_dump");
                }
                if (idx >= s.nodes.size()) {
                    return McpResult.error("INVALID_ARGUMENT",
                            "序号越界：当前快照只有 " + s.nodes.size() + " 个可点节点");
                }
                McpUiLogic.Node n = s.nodes.get(idx);
                ShellClient.Res t = ShellClient.run(ctx, BIN_INPUT, "tap",
                        String.valueOf(n.cx()), String.valueOf(n.cy()));
                if (t == null) {
                    return McpResult.error("NOT_AVAILABLE", ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
                }
                sleep(180);
                try { o.put("tapped", n.label); } catch (Exception ignored) { }
            }

            String oldSig = last == null ? "" : last.signature();
            boolean ascii = McpTypeLogic.isAscii(text);
            String method;
            ShellClient.Res r;
            if (ascii) {
                method = "input_text";
                r = ShellClient.run(ctx, BIN_INPUT, "text", McpTypeLogic.escapeInputText(text));
            } else {
                method = "clipboard_paste";
                try {
                    ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm == null) {
                        return McpResult.error("NOT_AVAILABLE", "系统剪贴板服务不可用（中文输入依赖剪贴板）");
                    }
                    cm.setPrimaryClip(ClipData.newPlainText("PocketOrca", text));
                } catch (Throwable t) {
                    return McpResult.error("INTERNAL", "写剪贴板失败: " + t.getClass().getSimpleName());
                }
                r = ShellClient.run(ctx, BIN_INPUT, "keyevent", "279");
            }
            if (r == null) {
                return McpResult.error("NOT_AVAILABLE", ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
            }

            if (submit) {
                sleep(120);
                ShellClient.run(ctx, BIN_INPUT, "keyevent", "66");
            }

            sleep(180);
            McpResult after = observe(ctx, trace, McpUiLogic.MAX_NODES_DEFAULT, "ui_type");

            String joined = joinedText(last);
            boolean verified = McpTypeLogic.verified(joined, text);
            // 粘贴是异步的：第一次没读到就再按一次粘贴键，然后重读一次（只重试一次）
            if (!verified && !ascii) {
                sleep(250);
                ShellClient.run(ctx, BIN_INPUT, "keyevent", "279");
                sleep(250);
                McpResult again = observe(ctx, trace, McpUiLogic.MAX_NODES_DEFAULT, "ui_type#retry");
                if (!again.isError) {
                    after = again;
                    joined = joinedText(last);
                    verified = McpTypeLogic.verified(joined, text);
                }
                try { o.put("paste_retried", true); } catch (Exception ignored) { }
            }

            try {
                o.put("typed_chars", text.length());
                o.put("method", method);
                o.put("submitted", submit);
                o.put("verified", verified);
                o.put("verifiable", McpTypeLogic.verifiable(text));
                if (!McpTypeLogic.verifiable(text)) {
                    o.put("note", "输入内容少于 2 个字符，无法用屏幕内容校验（不判失败）");
                } else if (!verified) {
                    o.put("note", "屏幕上没读到输入内容：可能没聚焦到输入框，或当前是密码框（内容被打码）");
                }
                if (after.isError) {
                    o.put("changed", (Object) null);
                    o.put("screen_note", "输入已发出，但重新读取屏幕失败，请再 ui_dump 确认");
                    return McpResult.json(o);
                }
                McpUiLogic.Dump now = last;
                o.put("changed", oldSig.length() == 0 || (now != null && !oldSig.equals(now.signature())));
            } catch (Exception ignored) { }
            return after.isError ? McpResult.json(o) : appendScreen(o);
        }

        private static void sleep(long ms) {
            try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
        }
    }

    /** 屏面全部文本拼一串（校验输入是否出现在界面上）。 */
    static String joinedText(McpUiLogic.Dump d) {
        if (d == null) return "";
        StringBuilder sb = new StringBuilder();
        for (McpUiLogic.Node n : d.nodes) {
            if (n.text != null && n.text.length() > 0) sb.append(n.text).append('\n');
            if (n.desc != null && n.desc.length() > 0) sb.append(n.desc).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 公共流程

    /** 观察当前屏：息屏/锁屏拒 → 黑名单拒 → dump → 压成编号表 → 存快照。 */
    private static McpResult observe(Context ctx, McpTrace trace, int maxNodes, String tag) {
        String blocked = precheck(ctx);
        if (blocked != null) return McpResult.error("NOT_AVAILABLE", blocked);

        long t0 = System.currentTimeMillis();
        // 一条 shell 跑完 dump+cat：少一次跨进程往返（每次 call 都有 binder 开销）
        ShellClient.Res r = ShellClient.run(ctx, BIN_SH, "-c",
                "/system/bin/uiautomator dump --compressed " + DUMP_PATH + " >/dev/null 2>&1; /system/bin/cat " + DUMP_PATH);
        long ms = System.currentTimeMillis() - t0;
        if (r == null) {
            return McpResult.error("NOT_AVAILABLE", ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
        }
        String xml = r.out;
        if (xml == null || xml.indexOf("<hierarchy") < 0) {
            String hint = r.out.trim();
            return McpResult.error("INTERNAL",
                    "uiautomator 没有返回节点树（界面持续动画/无节点树的应用，如游戏、部分自绘界面）"
                            + (hint.length() > 0 ? "：" + clip(hint, 120) : ""));
        }

        McpUiLogic.Dump d = McpUiLogic.compact(xml, maxNodes);
        String windowNote = windowGap(d.w, d.h, ctx);
        lastWindowNote = windowNote;
        if (d.nodes.isEmpty()) {
            // 空树不覆盖旧快照（旧快照可能有别的界面），但也不假装成功
            JSONObject o = new JSONObject();
            try {
                o.put("package", d.pkg);
                o.put("size", d.w + "x" + d.h);
                o.put("nodes", new org.json.JSONArray());
                o.put("count", 0);
                o.put("ms", ms);
                if (windowNote != null) o.put("window_note", windowNote);
                o.put("note", "这个界面没有可点击节点（Flutter 需开启 accessibility semantics；游戏/Canvas 自绘界面永远为空）。可改用用户手动操作。");
            } catch (Exception ignored) { }
            return McpResult.json(o);
        }

        last = d;
        lastAt = System.currentTimeMillis();

        JSONObject o = new JSONObject();
        try {
            o.put("package", d.pkg);
            o.put("size", d.w + "x" + d.h);
            o.put("count", d.nodes.size());
            o.put("raw_nodes", d.rawCount);
            if (d.truncated) o.put("truncated", true);
            o.put("nodes", d.nodesJson());
            o.put("ms", ms);
            if (windowNote != null) o.put("window_note", windowNote);
            if (McpUiLogic.blockedPkg(d.pkg)) o.put("blocked", McpUiLogic.blockReason(d.pkg));
        } catch (Exception ignored) { }
        if (trace != null) trace.proto(tag + " " + d.pkg + " nodes=" + d.nodes.size() + " " + ms + "ms");
        return McpResult.json(o);
    }

    /** 把最新屏面挂到结果里的 screen 字段。 */
    private static McpResult appendScreen(JSONObject o) {
        McpUiLogic.Dump s = last;
        if (s == null) return McpResult.json(o);
        try {
            JSONObject sc = new JSONObject();
            sc.put("package", s.pkg);
            sc.put("count", s.nodes.size());
            sc.put("nodes", s.nodesJson());
            o.put("screen", sc);
        } catch (Exception ignored) { }
        return McpResult.json(o);
    }

    /** 息屏/锁屏预检。vc191 起包内共享（ui_type / screen_capture 同护栏）。 */
    static String precheck(Context ctx) {
        ShellClient.Res r = ShellClient.run(ctx, BIN_SH, "-c",
                "dumpsys power 2>/dev/null | grep -m1 mWakefulness; "
                        + "dumpsys window 2>/dev/null | grep -m1 mDreamingLockscreen");
        if (r == null) {
            return ShellClient.Res.unavailableHint(ShellClient.state(ctx));
        }
        String out = r.out;
        if (out.indexOf("mWakefulness=Awake") < 0) {
            return "屏幕未点亮（熄屏/休眠中），拒绝界面操作。请先让用户点亮并解锁屏幕。";
        }
        if (out.indexOf("mDreamingLockscreen=true") >= 0) {
            return "当前处于锁屏状态，拒绝界面操作。请先让用户解锁屏幕。";
        }
        return null;
    }

    static String currentPkg(Context ctx) {
        ShellClient.Res r = ShellClient.run(ctx, BIN_SH, "-c",
                "dumpsys window 2>/dev/null | grep -m1 -E 'mCurrentFocus|mFocusedApp'");
        if (r == null) return "";
        String comp = McpShellLogic.parseForeground(r.out);
        int i = comp.indexOf('/');
        return i > 0 ? comp.substring(0, i) : comp;
    }

    /**
     * vc194：没有快照时的屏幕尺寸，两级都不依赖 shell 管道。
     *
     * 旧实现 `sh -c "wm size | grep -m1 'Override size\|Physical size'"` 必空（真机实测报
     * 「拿不到屏幕尺寸（wm size 失败）」）：Android 的 grep 是 toybox，不支持 BRE 的 `\|` 交替，
     * 模式永不命中 → stdout 空 → 解析 null。改成 argv 直调 `wm size`（不经 sh、不经 grep），
     * 解析留在 Java；连 shell 都不可用时再用 DisplayManager 物理尺寸兜底（零权限、零 shell）。
     */
    private static int[] screenSize(Context ctx) {
        try {
            ShellClient.Res r = ShellClient.run(ctx, BIN_WM, "size");
            if (r != null) {
                int[] wh = parseWmSize(r.out);
                if (wh != null) return wh;
            }
        } catch (Throwable ignored) { }
        return displaySize(ctx);
    }

    /** vc194：物理像素尺寸（Display.getRealMetrics），不走 shell、不要权限。 */
    static int[] displaySize(Context ctx) {
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return null;
            Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (d == null) return null;
            DisplayMetrics m = new DisplayMetrics();
            d.getRealMetrics(m);
            if (m.widthPixels > 0 && m.heightPixels > 0) {
                return new int[]{m.widthPixels, m.heightPixels};
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /**
     * "Physical size: 1080x2340" / "Override size: 720x1560" → {w,h}。
     * vc194：**Override 优先** —— 用户改过显示尺寸时 `input tap` 的坐标域是 Override 尺寸，
     * 拿物理尺寸做越界校验会把合法坐标判成越界（或反过来放过真越界的坐标）。
     */
    public static int[] parseWmSize(String out) {
        if (out == null) return null;
        int[] ov = sizeAfter(out, "Override size:");
        if (ov != null) return ov;
        return sizeAfter(out, "Physical size:");
    }

    private static int[] sizeAfter(String out, String key) {
        int i = out.indexOf(key);
        if (i < 0) return null;
        String tail = out.substring(i + key.length());
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*x\\s*(\\d+)").matcher(tail);
        if (!m.find()) return null;
        try {
            int w = Integer.parseInt(m.group(1));
            int h = Integer.parseInt(m.group(2));
            if (w <= 0 || h <= 0) return null;
            return new int[]{w, h};
        } catch (Throwable t) {
            return null;
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String x = s.trim();
        return x.length() > max ? x.substring(0, max) + "…" : x;
    }
}
