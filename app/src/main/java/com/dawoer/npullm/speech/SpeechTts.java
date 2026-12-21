package com.dawoer.npullm.speech;

import android.content.Context;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * vc166: TTS 引擎薄封装（sherpa-onnx OfflineTts，跑在 :tts 进程）。
 *
 * 与 vc165 的差别：
 *   - 模型目录不再是固定 models/tts，而是 active.txt 指向的模型根（多模型并存）
 *   - 装配交给 TtsConfigFactory（修 melo 的 dictDir/dataDir 语义）
 *   - spearker：按 OfflineTts.numSpeakers() 真实取值，sid 越界回落 0，并落 prefs
 *     供 UI 显示（:tts 与 main 是两进程，UI 只能通过 /health 读这个值）
 *   - 模型切换检测：active 目录变了 → 释放旧引擎重载
 *
 * 串行纪律：sherpa 引擎非线程安全，所有加载+推理都在 LOCK 下（D5）。
 */
public final class SpeechTts {

    private static final Object LOCK = new Object();

    private static OfflineTts tts;
    private static String loadedPath = "";
    private static long lastUsedMs;
    private static int speakers;
    private static int sampleRate;

    private SpeechTts() {}

    /** 当前生效模型根（无则 null）。 */
    public static File modelDir(Context c) {
        return SpeechConfig.activeDir(c, SpeechConfig.KIND_TTS);
    }

    public static String modelName(Context c) {
        return SpeechConfig.activeName(c, SpeechConfig.KIND_TTS);
    }

    /** 模型齐备（清单全 ✅）才谈得上可建引擎。 */
    public static boolean ready(Context c) {
        File d = modelDir(c);
        return d != null && ModelManifest.ready(d, SpeechConfig.KIND_TTS);
    }

    public static synchronized boolean loaded() {
        return tts != null;
    }

    public static synchronized int speakers() {
        return speakers;
    }

    public static synchronized int sampleRate() {
        return sampleRate;
    }

    /** 引擎空转回收：15 分钟无请求 release（vc256 放宽，省内存 vs 冷加载权衡）。 */
    public static void tick() {
        synchronized (LOCK) {
            // vc256: 空闲释放 5min→15min——melo 冷加载 2-3s 是"首字等 5s"的一部分，
            // 放宽窗口减少播报中途/再次播报的引擎重载。
            if (tts != null && System.currentTimeMillis() - lastUsedMs > 15L * 60 * 1000) {
                releaseLocked();
            }
        }
    }

    /** 停服务 / 换模型 / admin reload 时硬释放。 */
    public static void shutdown() {
        synchronized (LOCK) {
            releaseLocked();
        }
    }

    private static void releaseLocked() {
        if (tts != null) {
            try { tts.release(); } catch (Throwable ignore) {}
        }
        tts = null;
        loadedPath = "";
    }

    /**
     * 合成 → wav 文件绝对路径。sid < 0 用当前选中音色；越界回落 0。
     * 失败抛带原因的异常（服务端转 500 JSON，UI 直接显示这条文字）。
     */
    public static String synthesize(Context c, String text, int sid, float speed)
            throws Exception {
        if (text == null || text.trim().length() == 0) throw new Exception("文本为空");
        String t = text.trim();
        if (t.length() > 1000) t = t.substring(0, 1000);
        if (speed < 0.5f || speed > 2.0f) speed = 1.0f;

        synchronized (LOCK) {
            File dir = modelDir(c);
            if (dir == null) throw new Exception("还没有可用模型（先在语音页导入模型包）");
            if (!ModelManifest.ready(dir, SpeechConfig.KIND_TTS)) {
                throw new Exception("模型文件不齐：" + join(ModelManifest.missing(dir,
                        ModelManifest.detectFamily(dir, SpeechConfig.KIND_TTS),
                        ModelManifest.load(dir))));
            }
            ensureLoaded(dir);

            int n = speakers > 0 ? speakers : 1;
            int use = sid < 0 ? SpeechConfig.ttsSid() : sid;
            if (use < 0 || use >= n) use = 0;
            SpeechConfig.setTtsSid(use);
            lastUsedMs = System.currentTimeMillis();

            long _t0 = System.currentTimeMillis();
            GeneratedAudio audio = tts.generate(t, use, speed);
            // vc173: 真机诊断——每段合成耗时/音频长度/首 8 字，logcat -s PoTts 可看接缝是否正常
            try {
                int _n = (audio == null || audio.getSamples() == null) ? 0 : audio.getSamples().length;
                int _sr = audio == null ? 0 : audio.getSampleRate();
                android.util.Log.i("PoTts", "ms=" + (System.currentTimeMillis() - _t0)
                        + " len=" + t.length() + " audio_ms=" + (_sr > 0 ? _n * 1000L / _sr : 0)
                        + " head=" + t.substring(0, Math.min(8, t.length())));
            } catch (Throwable ignore) {}

            if (audio == null || audio.getSamples() == null || audio.getSamples().length == 0) {
                throw new Exception("合成结果为空（引擎未产出音频）");
            }
            File outDir = new File(c.getCacheDir(), "speech_out");
            if (!outDir.isDirectory() && !outDir.mkdirs()) throw new Exception("无法创建输出目录");
            File wav = new File(outDir, "tts-" + System.currentTimeMillis() + ".wav");
            writeWav(wav, audio.getSamples(), audio.getSampleRate());
            return wav.getPath();
        }
    }

    /**
     * vc257 (WP4-B): 流式合成——generateWithCallback 边生成边回调吐 PCM 块。
     * 返回采样率（回调前先定 AudioTrack 参数）。可中断：sink.abort 置位 →
     * 回调返 1 → sherpa 停止生成。锁纪律同 synthesize（引擎非线程安全）。
     */
    public interface PcmSink {
        void onChunk(float[] samples);
        void onSegmentEnd();
    }

    /**
     * vc275: sherpa 回调返回值语义——上游 sherpa-onnx v1.12.15 offline-tts.h L68-69 原文：
     *   "If the callback returns 0, then it stops generating;
     *    if the callback returns 1, then it keeps generating"
     * vc257 写反成 0=继续/1=停止 → TtsConfigFactory 设 maxNumSentences=1，每段按小句分批，
     * 第一批回调返回 0 直接停 → 每段只合成第一小句（听感「每段只念开头几个字就跳下一段」）。
     * 这解释了实测 frames/字数严重不符（57 字→0.54s，无逗号的 10 字句→1.64s 完整）。
     */
    public static int streamCallbackReturn(boolean abort) {
        return abort ? 0 : 1;
    }

    /** sherpa 回调宿主。d8 硬约束：named static class（匿名类炸 dex）。 */
    public static final class StreamCb implements kotlin.jvm.functions.Function1<float[], Integer> {
        private final PcmSink sink;
        private final java.util.concurrent.atomic.AtomicBoolean abort;
        public StreamCb(PcmSink sink, java.util.concurrent.atomic.AtomicBoolean abort) {
            this.sink = sink;
            this.abort = abort;
        }
        @Override public Integer invoke(float[] samples) {
            if (abort.get()) return streamCallbackReturn(true);   // 0 = 停止生成
            if (samples == null || samples.length == 0) return streamCallbackReturn(false);
            sink.onChunk(samples);
            return streamCallbackReturn(false);                   // 1 = 继续生成下一批
        }
    }

    /** 确保引擎已加载，返回采样率（AudioTrack 建轨前必须知道）。须在 LOCK 内。 */
    public static int streamPrepare(Context c) throws Exception {
        synchronized (LOCK) {
            File dir = modelDir(c);
            if (dir == null) throw new Exception("还没有可用模型（先在语音页导入模型包）");
            if (!ModelManifest.ready(dir, SpeechConfig.KIND_TTS)) {
                throw new Exception("模型文件不齐：见语音页模型清单");
            }
            ensureLoaded(dir);
            int sr = sampleRate > 0 ? sampleRate : 22050;
            return sr;
        }
    }

    /** 单段流式合成。整段生成期间持 LOCK（回调在 sherpa 原生线程里吐块）。 */
    public static void streamSynthesize(Context c, String text, int sid, float speed,
            PcmSink sink, java.util.concurrent.atomic.AtomicBoolean abort) throws Exception {
        String t = text == null ? "" : text.trim();
        if (t.length() == 0) throw new Exception("文本为空");
        if (t.length() > 1000) t = t.substring(0, 1000);
        if (speed < 0.5f || speed > 2.0f) speed = 1.0f;
        synchronized (LOCK) {
            File dir = modelDir(c);
            if (dir == null) throw new Exception("还没有可用模型（先在语音页导入模型包）");
            ensureLoaded(dir);
            int n = speakers > 0 ? speakers : 1;
            int use = sid < 0 ? SpeechConfig.ttsSid() : sid;
            if (use < 0 || use >= n) use = 0;
            SpeechConfig.setTtsSid(use);
            lastUsedMs = System.currentTimeMillis();
            long _t0 = System.currentTimeMillis();
            try {
                tts.generateWithCallback(t, use, speed, new StreamCb(sink, abort));
            } finally {
                sink.onSegmentEnd();
                try {
                    android.util.Log.i("PoTts", "stream ms=" + (System.currentTimeMillis() - _t0)
                            + " len=" + t.length()
                            + " head=" + t.substring(0, Math.min(8, t.length()))
                            + " aborted=" + abort.get());
                } catch (Throwable ignore) {}
            }
        }
    }

    /** 兼容 vc162-165 单参重载。 */
    public static String synthesize(Context c, String text, float speed) throws Exception {
        return synthesize(c, text, -1, speed);
    }

    /** 需在 LOCK 内调用。 */
    private static void ensureLoaded(File dir) throws Exception {
        String path = dir.getAbsolutePath();
        if (tts != null && path.equals(loadedPath)) return;
        if (tts != null) releaseLocked();
        // 加载失败要把原因原样抛出去（vc165 的黑盒教训：异常被吞 → UI 只能猜）
        OfflineTts engine;
        try {
            engine = new OfflineTts(null, TtsConfigFactory.build(dir));
        } catch (Throwable t) {
            throw new Exception("TTS 引擎加载失败：" + msg(t));
        }
        tts = engine;
        loadedPath = path;
        try {
            speakers = engine.numSpeakers();
        } catch (Throwable t) {
            speakers = 0;
        }
        try {
            sampleRate = engine.sampleRate();
        } catch (Throwable t) {
            sampleRate = 0;
        }
        if (speakers <= 0) speakers = 1;
        SpeechConfig.setTtsSpeakers(speakers);
        if (SpeechConfig.ttsSid() >= speakers) SpeechConfig.setTtsSid(0);
    }

    static String msg(Throwable t) {
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : m;
    }

    static String join(String[] a) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length; i++) {
            if (i > 0) sb.append(" / ");
            sb.append(a[i]);
        }
        return sb.toString();
    }

    /** float PCM → 16-bit mono WAV。 */
    static void writeWav(File out, float[] samples, int rate) throws Exception {
        int n = samples.length;
        int sr = rate > 0 ? rate : 22050;
        int dataLen = n * 2;
        OutputStream os = new FileOutputStream(out);
        try {
            java.io.ByteArrayOutputStream pcm = new java.io.ByteArrayOutputStream(dataLen);
            for (int i = 0; i < n; i++) {
                float v = samples[i];
                if (v > 1f) v = 1f;
                if (v < -1f) v = -1f;
                int s = (int) (v * 32767f);
                pcm.write(s & 0xff);
                pcm.write((s >> 8) & 0xff);
            }
            byte[] body = pcm.toByteArray();
            java.io.DataOutputStream w = new java.io.DataOutputStream(os);
            w.writeBytes("RIFF");
            w.writeInt(le(36 + body.length));
            w.writeBytes("WAVE");
            w.writeBytes("fmt ");
            w.writeInt(le(16));
            w.writeShort(le16(1));            // PCM
            w.writeShort(le16(1));            // mono
            w.writeInt(le(sr));
            w.writeInt(le(sr * 2));           // byte rate
            w.writeShort(le16(2));            // block align
            w.writeShort(le16(16));           // bits
            w.writeBytes("data");
            w.writeInt(le(body.length));
            w.write(body);
            w.flush();
        } finally {
            try { os.close(); } catch (Throwable ignore) {}
        }
    }

    /** 已经是 16bit PCM 字节流的 WAV 落盘（vc167 录音/上传共用）。 */
    static void writeWavPcm16(File out, byte[] body, int rate) throws Exception {
        int sr = rate > 0 ? rate : 16000;
        OutputStream os = new FileOutputStream(out);
        try {
            java.io.DataOutputStream w = new java.io.DataOutputStream(os);
            w.writeBytes("RIFF");
            w.writeInt(le(36 + body.length));
            w.writeBytes("WAVE");
            w.writeBytes("fmt ");
            w.writeInt(le(16));
            w.writeShort(le16(1));
            w.writeShort(le16(1));
            w.writeInt(le(sr));
            w.writeInt(le(sr * 2));
            w.writeShort(le16(2));
            w.writeShort(le16(16));
            w.writeBytes("data");
            w.writeInt(le(body.length));
            w.write(body);
            w.flush();
        } finally {
            try { os.close(); } catch (Throwable ignore) {}
        }
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    static int le(int v) {
        return Integer.reverseBytes(v);
    }

    static int le16(int v) {
        return Short.reverseBytes((short) v) & 0xffff;
    }
}
