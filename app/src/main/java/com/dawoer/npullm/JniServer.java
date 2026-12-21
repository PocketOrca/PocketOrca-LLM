package com.dawoer.npullm;

/**
 * JNI shim for the in-process OpenCL/CPU server (spec v0.2 T6, ocl+cpu
 * profiles). Runs llama-server on a dedicated thread inside the app
 * process: the app classloader namespace resolves libOpenCL.so through
 * the vendor public-libraries channel (sphal), pulling the whole Adreno
 * GPU stack (libOpenCL_adreno/libgsl/libCB) with zero bundling. The htp
 * profile keeps its verified exec-a-subprocess path.
 *
 * d8 constraint: no anonymous/inner classes/enums (bt34 NPE).
 */
final class JniServer {
    /**
     * vc221r3: OpenCL 后端的 Q4_K coopmat-dp4a 内核（kernel_gemm_coopk_q4_k_q8_1_dp4a*）
     * 在 Adreno 830 上算错 — 每层 Q4_K 都走它，输出恒定 token（Q4_0 的 coopk 内核正常）。
     * ggml_cl_coopk_dp4a_enabled() 用函数内 static 缓存 getenv() 结果，首次调用即定型；
     * 而 vc221r2 的修复只写在 applyExecEnvPolicy()（ProcessBuilder）里 —— 那只作用于
     * exec 子进程（htp/mtp/cpu）。GPU 档 "ocl" 走本类 in-process 路径，从不经过
     * ProcessBuilder，所以环境变量一直没生效（= Q4_K 依旧乱码的真因）。
     * 必须在 dlopen libggml-opencl 之前 setenv，且改的是本进程的 environ。
     */
    static final String ENV_COOPK_DP4A = "GGML_OPENCL_COOPK_DP4A";

    static {
        // 先注入再 loadLibrary：getenv 结果被 lib 内 static 缓存，晚于首次调用即无效。
        try {
            android.system.Os.setenv(ENV_COOPK_DP4A, "0", true);
            android.util.Log.i("npullm", "[jni] " + ENV_COOPK_DP4A + "="
                    + android.system.Os.getenv(ENV_COOPK_DP4A) + "（Q4_K coopk-dp4a 关闭）");
        } catch (Throwable t) {
            // 不许静默：失败必须进日志，否则 Q4_K 乱码会再次变成无证据的悬案
            android.util.Log.w("npullm", "[jni] setenv " + ENV_COOPK_DP4A + " 失败: " + t);
        }
        // v1.2.4: NDK verified runtime (v1.1 tree). The old Termux-lineage
        // stack (libggm * /libllm *) computes wrong logits on 8Gen2 (S23U GPU
        // garbled text, same root cause as the v1.2.2 CPU fix).
        // Dependency order (each DT_NEEDED chain is loaded transitively):
        //   ggml-base <- ggml-cpu / ggml-opencl / ggml <- llama <- mtmd
        //   <- llama-common <- llama-server-impl <- jnisrv
        // v1.2.4: libggml-opencl DT_NEEDED was rewritten libOCLstub.so ->
        // libOpenCL.so by build.sh (dynstr in-place patch), so this load now
        // resolves through the sphal vendor channel (manifest
        // uses-native-library) and hits the real Adreno driver. Before the
        // patch it resolved to the packaged stub -> platform IDs unavailable
        // -> silent CPU fallback (v1.2.3 "GPU 假可用").
        // vc248: cpu/opencl/hexagon 改 liblxgg 前缀（bmoe-server 扫描隔离，见
        // rename-libs-vc248.sh）——文件名与 soname 同步改写，JNI 名随之
        // （System.loadLibrary(X) 查找 lib<X>.so，故 X=lxgg-cpu → liblxgg-cpu.so；
        //  vc258 修正：vc248-257 曾写成 llxggml-* 无 lib 前缀，JNI 必 UnsatisfiedLinkError）。
        System.loadLibrary("ggml-base");
        System.loadLibrary("lxgg-cpu");
        System.loadLibrary("lxgg-opencl");
        System.loadLibrary("ggml");
        System.loadLibrary("llama");
        System.loadLibrary("mtmd");
        System.loadLibrary("llama-common");
        System.loadLibrary("llama-server-impl");
        System.loadLibrary("jnisrv");
    }

    /**
     * Blocking call running llama_server() on the calling thread; returns
     * the server exit code. writeFd (raw fd from a detached
     * ParcelFileDescriptor pipe write end) is dup2'ed onto fd 1 and 2, so
     * the entire server log flows to the Java-side reader. Call on a
     * dedicated thread — it blocks for the server's lifetime.
     */
    static native int startServer(String[] argv, int writeFd);

    /** Graceful stop: llama_server_terminate() (async-safe shutdown flag). */
    static native void stopServer();
}
