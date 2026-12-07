package com.dawoer.npullm;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * vc211：DSP vendor 库「源选择」。
 *
 * 背景（S23U 1129 实机）：
 *   E ggml-hex: FastRPC capability query failed (err 114)
 *   E ggml-hex: HTP0 failed to open session : uri file:///libggml-htp-v73.so?..._dom=cdsp&_session=0 error 0x72
 * 114 == 0x72 == AEE_ECONNREFUSED（Hexagon SDK AEEStdErr.h：Connection refused to DSP）。
 * 连 DSPRPC_GET_DSP_INFO 都被拒，说明 client 端 libcdsprpc 与设备侧 adsprpcd/DSP
 * 固件对不上（AIDL 服务名/传输协议代际差异），而不是符号缺失或量化内核问题。
 * 打包的 libcdsprpc 是从 A16 机型取的；S23U 是 Android 14 OneUI。
 * 同族故障证据：llama.cpp #27677（同一 114→v73→0x72 三连，仅因 LD_LIBRARY_PATH
 * 里多了另一份 vendor 库就复现/消失）。
 *
 * 策略：**设备自己的 vendor 库优先**，捆绑库仅兜底。
 *   - 判据 = 设备文件可读 && .dynsym 覆盖 htp-drv.cpp 里 dlsym(required) 的全部符号
 *     && md5 与捆绑不同（相同则无意义，直接维持现状）。
 *   - 主判（libcdsprpc.so）用设备版时，整套 vendor 闭包也尽量用设备版，避免代际混搭；
 *     设备缺某个再回落捆绑并日志说明。
 *   - 逃逸阀：npullm-htp-env.json 内含 "vendor_src":"apk" → 全用捆绑（S25 若回归可一条
 *     配置回滚，不用卸包）。
 *
 * vc212（1129 同日）：**闭包必须从 ELF DT_NEEDED 读，不能靠固定白名单猜代际。**
 *   S23U 实测：device 版 libcdsprpc.so 还需要 vendor.qti.hardware.dsp@1.0.so（HIDL 版，
 *   不是 -V1-ndk），白名单没有 → linker 直接拒绝：
 *     dlopen failed: library "vendor.qti.hardware.dsp@1.0.so" not found: needed by
 *     /data/data/com.dawoer.npullm/files/vqti/libcdsprpc.so
 *   → HTP 设备注册为空 → `--device HTP0` 报 invalid device（vc96 同一个下游症状）。
 *   vc212 在放完主判后按 DT_NEEDED 做传递闭包补齐（closeDeps），设备版取不到的才回落捆绑。
 *
 * 为什么复制而不是直接指向：Android 10+ untrusted_app 不能 dlopen /vendor/lib64 下的
 * 非 public 库（命名空间隔离），但复制到应用私有目录后 label 变 app_data_file 即可加载。
 *
 * 纯 Java（无 android.*），JVM 测试可对真实 .so 与临时目录全跑。
 */
final class VendorDsp {

    private VendorDsp() { }

    static final String PRIMARY = "libcdsprpc.so";

    /** 需要就位的 vendor 库（顺序=尝试顺序无关）。不含 libc++/libdmabufheap：那两件由
     *  SysLibStubs 的 A17 符号门单独处理，混进来会破坏 vc210 的判定语义。 */
    static final String[] LIBS = {
            PRIMARY,
            "vendor.qti.hardware.dsp-V1-ndk.so",
            "android.hardware.common-V2-ndk.so",
            "libvmmem.so",
            "libbinder_ndk.so",
            "libhidlbase.so",
            "libutils.so",
            "libbase.so",
            "libcutils.so",
            "libhardware.so",
    };

    /** htp-drv.cpp 中 dlsym(..., false) 的必需要在册符号（字符串化名）。缺一个就跑不起来。 */
    static final String[] REQ_SYMS = {
            "rpcmem_alloc", "rpcmem_free", "rpcmem_to_fd",
            "fastrpc_mmap", "fastrpc_munmap",
            "dspqueue_create", "dspqueue_close", "dspqueue_export",
            "dspqueue_write", "dspqueue_read",
            "remote_handle64_open", "remote_handle64_invoke",
            "remote_handle_control", "remote_handle64_control",
            "remote_session_control", "remote_handle64_close",
    };

    /** 系统 vendor 库目录（按序探测）。 */
    static final String[] SYS_DIRS = {"/vendor/lib64", "/system/lib64"};

    /** APK 内 vendor 库条目前缀。 */
    static final String APK_LIB_PREFIX = "lib/arm64-v8a/";

    /**
     * 准备 vendor 目录：清空重建，按判据放入设备版或捆绑版。
     *
     * @param apkFile   APK 自身（sourceDir），仅兜底解包用；可为 null（APK 里没有该条目的机型）
     * @param outDir    filesDir/vqti
     * @param nativeDir 安装后的 lib/arm64 目录（PM 已提取的捆绑库在这）
     * @param forceBundled true = 强制捆绑（逃逸阀）
     * @param log       逐行日志
     * @return 目录（含至少一个库）或 null（彻底不可用）
     */
    static File prepare(File apkFile, File outDir, File nativeDir, boolean forceBundled,
                        List<String> log) {
        return prepare(apkFile, outDir, nativeDir, forceBundled, log, SYS_DIRS);
    }

    /** 可注入系统目录的重载（JVM 测试用临时目录仿设备）。 */
    static File prepare(File apkFile, File outDir, File nativeDir, boolean forceBundled,
                        List<String> log, String[] sysDirs) {
        if (sysDirs == null || sysDirs.length == 0) sysDirs = SYS_DIRS;
        try {
            if (nativeDir == null || !nativeDir.isDirectory()) return null;
            clear(outDir);
            if (!outDir.isDirectory() && !outDir.mkdirs() && !outDir.isDirectory()) {
                add(log, "[vqti] 目录不可建: " + outDir);
                return null;
            }

            String bundledMd5 = md5(new File(nativeDir, PRIMARY));
            String devicePrimary = null;
            String deviceDir = null;
            String why = null;
            if (forceBundled) {
                why = "强制 vendor_src=apk";
            } else {
                for (int i = 0; i < sysDirs.length; i++) {
                    File f = new File(sysDirs[i], PRIMARY);
                    if (!f.canRead()) { why = sysDirs[i] + " 不可读"; continue; }
                    String m = md5(f);
                    if (m == null) { why = sysDirs[i] + " 读取失败"; continue; }
                    if (m.equals(bundledMd5)) { // 与捆绑完全一致 → 用谁都没区别，维持现状
                        why = "设备 " + sysDirs[i] + " 版与捆绑 md5 相同(" + m + ")";
                        continue;
                    }
                    Set<String> syms = SysLibStubs.dynSyms(f, true);
                    if (syms == null) { why = sysDirs[i] + " 非 ELF64"; continue; }
                    String miss = firstMissing(syms, REQ_SYMS);
                    if (miss != null) { why = sysDirs[i] + " 缺符号 " + miss; continue; }
                    devicePrimary = m;
                    deviceDir = sysDirs[i];
                    break;
                }
            }

            boolean useDevice = devicePrimary != null;
            add(log, useDevice
                    ? "[vqti] 主判=设备库 " + deviceDir + "/" + PRIMARY + " (md5 " + devicePrimary
                      + ")，捆绑版 md5 " + bundledMd5
                    : "[vqti] 主判=捆绑库 " + PRIMARY + " (md5 " + bundledMd5 + ")"
                      + (why == null ? "" : "；原因: " + why));

            int placed = 0;
            for (int i = 0; i < LIBS.length; i++) {
                String name = LIBS[i];
                File bundled = new File(nativeDir, name);
                if (useDevice) {
                    File dev = findInSys(name, sysDirs);
                    if (dev != null && copy(dev, new File(outDir, name))) {
                        add(log, "[vqti] " + name + " <- " + dev.getPath() + " (设备版 md5 " + md5(dev) + ")");
                        placed++;
                        continue;
                    }
                    if (bundled.canRead()) {
                        add(log, "[vqti] " + name + " 设备缺，回落捆绑版(未前置)");
                        placed++; // nativeDir 已在搜索路径里，无需再放
                        continue;
                    }
                    add(log, "[vqti] " + name + " 设备与捆绑都没有（跳过）");
                    continue;
                }
                // 捆绑模式：nativeDir 有就直接用；没有（PM 跳过非 lib* 条目）才从 APK 解出来
                if (bundled.canRead()) { placed++; continue; }
                if (apkFile != null && extract(apkFile, outDir, APK_LIB_PREFIX + name)) {
                    add(log, "[vqti] " + name + " <- apk 自解 (捆绑)");
                    placed++;
                    continue;
                }
                add(log, "[vqti] " + name + " 捆绑缺失且 APK 无条目（跳过）");
            }
            // vc212: 闭包补齐。固定白名单猜不出代际差异（S23U 的 libcdsprpc 需要 HIDL 版
            // vendor.qti.hardware.dsp@1.0.so），必须按 ELF 头里的 DT_NEEDED 传递补齐。
            if (placed > 0) closeDeps(outDir, nativeDir, sysDirs, log);
            return placed > 0 ? outDir : null;
        } catch (Throwable t) {
            add(log, "[vqti] 准备异常: " + t);
            return null;
        }
    }

    /** 系统库附加目录（闭包解析用，不参与主判顺序）。 */
    static final String[] EXTRA_DIRS = {"/vendor/lib64/hw", "/odm/lib64", "/system/lib64/hw"};

    /** 闭包解析时一律不复制：C/C++ 运行时由 linker 与 SysLibStubs(vc210 符号门) 负责，
     *  复制进 vqti 会抢在 stub 之前命中，破坏那套判定语义。 */
    static final String[] NOCOPY = {
            "libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so",
            "libstdc++.so", "libc++.so", "libdmabufheap.so", "libc++_shared.so",
    };

    static boolean noCopy(String name) {
        for (int i = 0; i < NOCOPY.length; i++) if (NOCOPY[i].equals(name)) return true;
        return false;
    }

    /**
     * vc212：按 DT_NEEDED 传递闭包补齐 outDir。
     *
     * 事故（S23U 1129）：vc211 只前置固定白名单，而设备版 libcdsprpc.so 还依赖
     * vendor.qti.hardware.dsp@1.0.so（HIDL 版，不是 -V1-ndk 的 AIDL 版）。白名单猜不到，
     * 于是 linker 在 dlopen 阶段就拒绝：library "vendor.qti.hardware.dsp@1.0.so" not found →
     * ggml-hex 的 HTP 设备表为空 → `--device HTP0` 报 invalid device（vc96 同款下游症状）。
     *
     * @return 新复制的件数
     */
    static int closeDeps(File outDir, File nativeDir, String[] sysDirs, List<String> log) {
        List<File> queue = new ArrayList<>();
        File[] fs = outDir == null ? null : outDir.listFiles();
        if (fs != null) for (int i = 0; i < fs.length; i++) {
            if (fs[i].isFile() && fs[i].getName().endsWith(".so")) queue.add(fs[i]);
        }
        Set<String> seen = new HashSet<>();
        int added = 0;
        for (int qi = 0; qi < queue.size(); qi++) {
            File f = queue.get(qi);
            List<String> need = needed(f);
            if (need == null) {
                add(log, "[vqti] 闭包: " + f.getName() + " DT_NEEDED 不可解析（跳过）");
                continue;
            }
            for (int i = 0; i < need.size(); i++) {
                String name = need.get(i);
                if (name == null || !seen.add(name)) continue;
                File dst = new File(outDir, name);
                if (dst.canRead()) continue;              // 已在 vqti（种子或已复制）
                if (noCopy(name)) {
                    add(log, "[vqti] 闭包: " + name + " 归 linker/SysLibStubs（不复制）");
                    continue;
                }
                File dev = findInSysExt(name, sysDirs);
                if (dev != null && copy(dev, dst)) {
                    add(log, "[vqti] 闭包补充: " + f.getName() + " 需要 " + name
                            + " <- " + dev.getPath());
                    queue.add(dst);
                    added++;
                    continue;
                }
                File bundled = nativeDir == null ? null : new File(nativeDir, name);
                if (bundled != null && bundled.canRead()) {
                    add(log, "[vqti] 闭包: " + name + " 设备缺，用捆绑版(未前置)");
                    continue;
                }
                add(log, "[vqti] 闭包告警: " + f.getName() + " 需要 " + name + "，设备与捆绑都没有");
            }
        }
        if (added > 0) add(log, "[vqti] 闭包补齐 " + added + " 件");
        return added;
    }

    static File findInSysExt(String name, String[] sysDirs) {
        File f = findInSys(name, sysDirs);
        if (f != null) return f;
        for (int i = 0; i < EXTRA_DIRS.length; i++) {
            File g = new File(EXTRA_DIRS[i], name);
            if (g.canRead()) return g;
        }
        return null;
    }

    // ---------------- ELF64 DT_NEEDED 读取（纯 byte[] 解析，无依赖） ----------------

    /**
     * 取 ELF64-LE 的 DT_NEEDED 依赖名列表。先走 section header(.dynamic)；
     * 段表被 strip 掉时退回 program header(PT_DYNAMIC + PT_LOAD 做 vaddr→offset)。
     * 任何异常/非 ELF64-LE → null。
     */
    static List<String> needed(File so) {
        try {
            if (so == null || !so.canRead()) return null;
            long len = so.length();
            if (len <= 64 || len > 64L * 1024 * 1024) return null;
            byte[] d = java.nio.file.Files.readAllBytes(so.toPath());
            if (d.length < 64) return null;
            if ((d[0] & 0xff) != 0x7f || d[1] != 'E' || d[2] != 'L' || d[3] != 'F') return null;
            if (d[4] != 2 || d[5] != 1) return null;      // ELFCLASS64 + little-endian
            List<String> r = neededFromSections(d);
            if (r == null) r = neededFromSegments(d);
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    private static List<String> neededFromSections(byte[] d) {
        long shoff = u64(d, 0x28);
        int shentsize = (int) u16(d, 0x3a);
        int shnum = (int) u16(d, 0x3c);
        if (shoff <= 0 || shentsize < 64 || shnum <= 0) return null;
        if (shoff + (long) shnum * shentsize > d.length) return null;
        for (int i = 0; i < shnum; i++) {
            int sh = (int) (shoff + (long) i * shentsize);
            if (u32(d, sh + 4) != 6L) continue;           // SHT_DYNAMIC
            long dynOff = u64(d, sh + 0x18);
            long dynSize = u64(d, sh + 0x20);
            int link = (int) u32(d, sh + 0x28);
            if (link < 0 || link >= shnum) return null;
            int strSh = (int) (shoff + (long) link * shentsize);
            long strOff = u64(d, strSh + 0x18);
            long strSize = u64(d, strSh + 0x20);
            List<String> out = new ArrayList<>();
            long end = Math.min(dynOff + dynSize, d.length);
            for (long o = dynOff; o + 16 <= end; o += 16) {
                int e = (int) o;
                if (u64(d, e) != 1L) continue;            // DT_NEEDED
                String s = readStr(d, strOff, strSize, u64(d, e + 8));
                if (s != null) out.add(s);
            }
            return out;
        }
        return null;
    }

    private static List<String> neededFromSegments(byte[] d) {
        long phoff = u64(d, 0x20);
        int phentsize = (int) u16(d, 0x36);
        int phnum = (int) u16(d, 0x38);
        if (phoff <= 0 || phentsize < 56 || phnum <= 0) return null;
        if (phoff + (long) phnum * phentsize > d.length) return null;
        long dynOff = -1;
        long dynSize = 0;
        long strVa = -1;
        List<Long> offs = new ArrayList<>();
        for (int i = 0; i < phnum; i++) {
            int ph = (int) (phoff + (long) i * phentsize);
            if (u32(d, ph) == 2L) {                       // PT_DYNAMIC
                dynOff = u64(d, ph + 0x08);
                dynSize = u64(d, ph + 0x20);
            }
        }
        if (dynOff < 0) return null;
        long end = Math.min(dynOff + dynSize, d.length);
        for (long o = dynOff; o + 16 <= end; o += 16) {
            int e = (int) o;
            long tag = u64(d, e);
            if (tag == 5L) strVa = u64(d, e + 8);         // DT_STRTAB
            else if (tag == 1L) offs.add(u64(d, e + 8));  // DT_NEEDED
        }
        if (offs.isEmpty()) return new ArrayList<>();
        if (strVa < 0) return null;
        long strOff = vaToOff(d, phoff, phentsize, phnum, strVa);
        if (strOff < 0) return null;
        List<String> out = new ArrayList<>();
        for (int i = 0; i < offs.size(); i++) {
            String s = readStr(d, strOff, d.length - strOff, offs.get(i));
            if (s != null) out.add(s);
        }
        return out;
    }

    private static long vaToOff(byte[] d, long phoff, int phentsize, int phnum, long va) {
        for (int i = 0; i < phnum; i++) {
            int ph = (int) (phoff + (long) i * phentsize);
            if (u32(d, ph) != 1L) continue;               // PT_LOAD
            long off = u64(d, ph + 0x08);
            long vaddr = u64(d, ph + 0x10);
            long filesz = u64(d, ph + 0x20);
            if (va >= vaddr && va < vaddr + filesz) return off + (va - vaddr);
        }
        return -1;
    }

    private static String readStr(byte[] d, long strOff, long strSize, long offInStr) {
        if (strOff <= 0 || offInStr < 0 || offInStr >= strSize) return null;
        int p = (int) (strOff + offInStr);
        if (p <= 0 || p >= d.length) return null;
        int q = p;
        while (q < d.length && d[q] != 0) q++;
        if (q <= p) return null;
        return new String(d, p, q - p, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static long u16(byte[] d, int o) {
        return (d[o] & 0xffL) | ((d[o + 1] & 0xffL) << 8);
    }

    private static long u32(byte[] d, int o) {
        return (d[o] & 0xffL) | ((d[o + 1] & 0xffL) << 8)
                | ((d[o + 2] & 0xffL) << 16) | ((d[o + 3] & 0xffL) << 24);
    }

    private static long u64(byte[] d, int o) {
        return u32(d, o) | (u32(d, o + 4) << 32);
    }

    /** 首个缺失符号，全在则 null。 */
    static String firstMissing(Set<String> have, String[] need) {
        for (int i = 0; i < need.length; i++) if (!have.contains(need[i])) return need[i];
        return null;
    }

    static File findInSys(String name) {
        return findInSys(name, SYS_DIRS);
    }

    static File findInSys(String name, String[] sysDirs) {
        if (sysDirs == null) return null;
        for (int i = 0; i < sysDirs.length; i++) {
            File f = new File(sysDirs[i], name);
            if (f.canRead()) return f;
        }
        return null;
    }

    static void clear(File dir) {
        try {
            File[] fs = dir.listFiles();
            if (fs == null) return;
            for (int i = 0; i < fs.length; i++) { try { fs[i].delete(); } catch (Throwable ignored) { } }
        } catch (Throwable ignored) { }
    }

    static boolean copy(File src, File dst) {
        File tmp = new File(dst.getPath() + ".tmp");
        try {
            InputStream in = new java.io.FileInputStream(src);
            FileOutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.close();
            in.close();
            if (!tmp.renameTo(dst)) { tmp.delete(); return false; }
            dst.setReadable(true, false);
            return true;
        } catch (Throwable t) {
            try { tmp.delete(); } catch (Throwable ignored) { }
            return false;
        }
    }

    /** 从 APK zip 解出单个条目到 outDir；成功 true。 */
    static boolean extract(File apkFile, File outDir, String entry) {
        java.util.zip.ZipFile zf = null;
        try {
            zf = new java.util.zip.ZipFile(apkFile);
            java.util.zip.ZipEntry e = zf.getEntry(entry);
            if (e == null) return false;
            File dst = new File(outDir, entry.substring(entry.lastIndexOf('/') + 1));
            File tmp = new File(dst.getPath() + ".tmp");
            InputStream in = zf.getInputStream(e);
            FileOutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.close();
            in.close();
            if (!tmp.renameTo(dst)) { tmp.delete(); return false; }
            dst.setReadable(true, false);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (zf != null) try { zf.close(); } catch (Throwable ignored) { }
        }
    }

    /** md5 hex；不可读/失败返回 null。 */
    static String md5(File f) {
        try {
            if (f == null || !f.canRead()) return null;
            MessageDigest md = MessageDigest.getInstance("MD5");
            InputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            in.close();
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < d.length; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void add(List<String> log, String line) {
        if (log != null) log.add(line);
        System.err.println(line);
    }
}
