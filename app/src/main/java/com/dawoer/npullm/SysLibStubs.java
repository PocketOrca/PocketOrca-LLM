package com.dawoer.npullm;

import java.io.File;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * vc118 批1（A17 热修）：stub 目录追加「指向系统库」的 symlink。
 *
 * 根因（8T A17 分析稿 §2，1015 定案）：exec 子进程的 bionic 按 soname 去重，
 * LD_LIBRARY_PATH 前置目录里的捆绑旧库抢先占位 → A17 系统库需求的新符号
 * （libc++ __hash_memory / libdmabufheap 3 参 Alloc）悬空 → CANNOT LINK。
 * 修法 = stub 目录放 <lib> -> /system/lib64/<lib> 的 symlink，目录置于
 * LD_LIBRARY_PATH 最前，系统新库按 soname 胜出。qwerkilo 已真机验证该方向。
 *
 * vc210（S23U 反向回归修复）：上面的修法当初是无条件的，在 Android 14/OneUI
 * 上把打包的全符号 libc++.so 也一起遮蔽了 —— 系统 libc++ 不导出
 * `_ZTVNSt3__114basic_ifstreamIcNS_11char_traitsIcEEEE`（捆绑 libhidlbase.so 的
 * UND），DLOPEN libhidlbase 失败 → libcdsprpc 连带失败 → HTP 注册为空 →
 * `--device HTP0` 报 invalid device。故改为能力门：只有系统库确实覆盖
 * 「捆绑闭包向 libc++.so 索要的全部符号」时才建链，否则不建（并清掉旧链），
 * 保持捆绑全符号库解析。判据来自二进制本身，零机型/零 Android 版本分支。
 *
 * 纯 static 工具：无实例、无匿名类、无内部类（d8 纪律）。零 android.* 依赖，
 * JVM 逻辑测试（main/java 路径）可直接对真实临时目录与真实 .so 跑用例。
 */
final class SysLibStubs {

    private SysLibStubs() { } // no instances

    /**
     * vc210：向 libc++.so 索要 C++ 运行时的打包闭包库（相对 nativeDir 的文件名）。
     * 门禁只统计「这些库的 UND 符号 ∩ 捆绑 libc++.so 的导出符号」，即闭包真正
     * 依赖的 C++ 符号集合 —— 不预设任何 libc++ 版本，也不枚举机型。
     */
    static final String[] LIBCXX_CONSUMERS = {
            "libhidlbase.so", "libutils.so", "libbase.so", "libcutils.so",
            "libhardware.so", "libcdsprpc.so", "libdmabufheap.so",
    };

    /**
     * 对每个 lib：目标 <systemLibDir>/<lib> 不存在 → 跳过并计数（降级，
     * 不建死链）；否则 delete 旧链接 + createSymbolicLink(stubDir/<lib> →
     * 目标)，幂等（重复调用=重建同链）。逐条失败抛至调用方的 catch；
     * 3 参重载的日志走 System.err 兜底镜像。
     *
     * @return 成功建立的 symlink 数（跳过不计成功）
     */
    static int ensure(File stubDir, String[] libs, String systemLibDir) {
        return ensure(stubDir, libs, systemLibDir, null);
    }

    /** 4 参重载：okOut 非空时逐条收集动作行（由调用方透传引擎日志页）。 */
    static int ensure(File stubDir, String[] libs, String systemLibDir, List<String> okOut) {
        int made = 0;
        for (String lib : libs) {
            File target = new File(systemLibDir, lib);
            if (!target.canRead()) {
                String skip = "[syslib-stub] 跳过 " + lib + "（" + systemLibDir
                        + " 下不存在，不建死链；维持原库解析路径）";
                System.err.println(skip);
                if (okOut != null) okOut.add(skip);
                continue;
            }
            made += link(stubDir, lib, target, okOut);
        }
        return made;
    }

    /**
     * vc210 门禁版：建链前先用 shadowBlocker 验证「系统库覆盖捆绑闭包的 C++ 符号」。
     * 不满足 → 删掉可能存在的旧链（否则上一版的链会继续遮蔽）+ 记日志 + 不建链，
     * 解析退回捆绑全符号 libc++.so。consumers/bundledLib 为空则等价于 ensure。
     *
     * @return 建立成功 1，跳过/失败 0
     */
    static int ensureGated(File stubDir, String lib, String systemLibDir,
                           File bundledLib, File[] consumers, List<String> okOut) {
        File target = new File(systemLibDir, lib);
        String skip = null;
        if (!target.canRead()) {
            skip = "[syslib-stub] 跳过 " + lib + "（" + systemLibDir
                    + " 下不存在，不建死链；维持原库解析路径）";
        } else if (consumers != null && consumers.length > 0 && bundledLib != null) {
            String blocker = shadowBlocker(target, bundledLib, consumers);
            if (blocker != null) {
                skip = "[syslib-stub] 跳过 " + lib + "（系统库能力不足，改走捆绑全符号库）: " + blocker;
            }
        }
        if (skip != null) {
            try {
                File link = new File(stubDir, lib);
                if (link.exists() || Files.isSymbolicLink(link.toPath())) link.delete();
            } catch (Throwable ignored) { } // 删不掉也只是维持旧行为，不阻断启动
            System.err.println(skip);
            if (okOut != null) okOut.add(skip);
            return 0;
        }
        return link(stubDir, lib, target, okOut);
    }

    /**
     * vc210 判据：返回 null = 系统库可安全遮蔽捆绑 libc++；否则返回缺口说明。
     *
     * 算法：need = ∪(consumers 的 UND 符号) ∩ (bundledLib 的导出符号)；
     * 缺 = need - (systemLib 的导出符号)。任一步 .so 解析失败都返回说明串
     * （=宁可保留捆绑库，不冒断链风险）。
     */
    static String shadowBlocker(File systemLib, File bundledLib, File[] consumers) {
        Set<String> sysDef = dynSyms(systemLib, true);
        if (sysDef == null) return "系统 " + systemLib.getName() + " 无法解析为 ELF64";
        Set<String> bundledDef = dynSyms(bundledLib, true);
        if (bundledDef == null) return "捆绑 " + bundledLib.getName() + " 无法解析为 ELF64";
        Set<String> missing = new HashSet<>();
        String firstConsumer = null;
        int need = 0;
        for (int i = 0; i < consumers.length; i++) {
            File c = consumers[i];
            if (c == null || !c.canRead()) continue;
            Set<String> und = dynSyms(c, false);
            if (und == null) continue;
            for (String s : und) {
                if (!bundledDef.contains(s)) continue; // 非 libc++ 提供 → 不归本门管
                need++;
                if (!sysDef.contains(s)) {
                    missing.add(s);
                    if (firstConsumer == null) firstConsumer = c.getName();
                }
            }
        }
        if (missing.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        sb.append(firstConsumer == null ? "闭包" : firstConsumer).append(" 等向 libc++ 索要 ")
          .append(need).append(" 个符号，系统库缺 ").append(missing.size()).append(" 个，例如 ");
        int shown = 0;
        for (String m : missing) {
            if (shown >= 3) break;
            if (shown > 0) sb.append(", ");
            sb.append(m);
            shown++;
        }
        return sb.toString();
    }

    /** 按文件名在 dir 下挑选真实存在的闭包库（门禁只认真实文件）。 */
    static File[] closureLibs(File dir, String[] names) {
        if (dir == null || names == null) return new File[0];
        java.util.ArrayList<File> out = new java.util.ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            File f = new File(dir, names[i]);
            if (f.canRead()) out.add(f);
        }
        return out.toArray(new File[0]);
    }

    private static int link(File stubDir, String lib, File target, List<String> okOut) {
        try {
            stubDir.mkdirs();
            File link = new File(stubDir, lib);
            link.delete(); // 幂等：旧链接/旧文件一律刷新重建（nativeDir 可随重装变化）
            Files.createSymbolicLink(link.toPath(), target.toPath());
            String ok = "[syslib-stub] " + lib + " -> " + target.getPath();
            System.err.println(ok);
            if (okOut != null) okOut.add(ok);
            return 1;
        } catch (Throwable t) {
            // 逐条失败写日志并继续（部分失败计数语义），不抛出、不中断后续 lib
            String bad = "[syslib-stub] " + lib + " symlink 失败（该库维持原解析路径）: " + t;
            System.err.println(bad);
            if (okOut != null) okOut.add(bad);
            return 0;
        }
    }

    // ---------------- ELF64 .dynsym 读取（无依赖、纯 byte[] 解析） ----------------

    /**
     * 取 .dynsym 符号名集合；definedOnly=true 取「有定义」（st_shndx != 0），
     * false 取「未定义/外部引用」（st_shndx == 0）。
     * 任何异常/非 ELF64-LE/无 .dynsym → 返回 null（调用方按不可用处理）。
     */
    static Set<String> dynSyms(File so, boolean definedOnly) {
        try {
            if (so == null || !so.canRead()) return null;
            if (so.length() <= 0 || so.length() > 64L * 1024 * 1024) return null;
            byte[] d = Files.readAllBytes(so.toPath());
            if (d.length < 64) return null;
            if ((d[0] & 0xff) != 0x7f || d[1] != 'E' || d[2] != 'L' || d[3] != 'F') return null;
            if (d[4] != 2 || d[5] != 1) return null; // ELFCLASS64 + little-endian
            long shoff = u64(d, 0x28);
            int shentsize = (int) u16(d, 0x3a);
            int shnum = (int) u16(d, 0x3c);
            if (shoff <= 0 || shentsize < 64 || shnum <= 0) return null;
            if (shoff + (long) shnum * shentsize > d.length) return null;

            long symOff = -1;
            long symSize = 0;
            long symEnt = 0;
            int symLink = -1;
            long strOff = -1;
            for (int i = 0; i < shnum; i++) {
                int sh = (int) (shoff + (long) i * shentsize);
                long type = u32(d, sh + 4);
                if (type == 11L && symOff < 0) { // SHT_DYNSYM
                    symOff = u64(d, sh + 0x18);
                    symSize = u64(d, sh + 0x20);
                    symLink = (int) u32(d, sh + 0x28);
                    symEnt = u64(d, sh + 0x38);
                }
            }
            if (symOff <= 0 || symEnt < 24 || symLink < 0 || symLink >= shnum) return null;
            int strSh = (int) (shoff + (long) symLink * shentsize);
            strOff = u64(d, strSh + 0x18);
            if (strOff <= 0) return null;

            Set<String> out = new HashSet<>();
            long n = symSize / symEnt;
            for (long i = 0; i < n; i++) {
                int e = (int) (symOff + i * symEnt);
                if (e + 24 > d.length) break;
                boolean isDefined = u16(d, e + 6) != 0L; // st_shndx != SHN_UNDEF
                if (definedOnly != isDefined) continue;
                long nameOff = u32(d, e);
                if (nameOff <= 0) continue;
                int p = (int) (strOff + nameOff);
                if (p <= 0 || p >= d.length) continue;
                int q = p;
                while (q < d.length && d[q] != 0) q++;
                if (q > p) out.add(new String(d, p, q - p, java.nio.charset.StandardCharsets.UTF_8));
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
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
}
