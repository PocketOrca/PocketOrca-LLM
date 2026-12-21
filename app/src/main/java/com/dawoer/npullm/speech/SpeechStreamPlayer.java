package com.dawoer.npullm.speech;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * vc257 (WP4-B)：:tts 进程内连续 PCM 播报器。
 *
 * 根因回顾（vc256-A 只缓解未治本）：旧链逐段「合成完→MediaPlayer 播完→再合成」，
 * melo RTF>1 + LLM 抢 SoC → 段间停 3s~20s。本类把合成与播放接成流：
 *   append(seg) 入队 → worker 线程逐段 SpeechTts.streamSynthesize
 *   （generateWithCallback 边生成边吐 float[] 块）→ 静音裁剪/淡入淡出 →
 *   PCM16 LE → AudioTrack.write(WRITE_BLOCKING) 连续出声。
 * 段间：AudioTrack 缓冲把上一段尾部播放与下一段首块生成重叠；
 * 每段首尾静音裁剪（melo 尾部死气）压掉接缝空音。
 * 打断：stop() 置 abort → sherpa 回调返 1 停止生成 + AudioTrack pause/flush，
 * 写出按 ≤8192B 分片（~百 ms）逐片查 abort，目标打断 ≤300ms。
 *
 * d8 硬约束：本类所有回调/Runnable 均 named static class，零匿名类。
 */
public final class SpeechStreamPlayer {

    private static final Object LOCK = new Object();

    private static Worker worker;                 // 持 job 引用，stop 时置 abort
    private static volatile boolean playing;
    private static volatile long curEpoch = 0;    // 播报代次：append 带新代次=顶掉旧播报
    private static volatile int jobSeq;           // 播报任务代次（新任务顶掉旧任务）
    private static volatile int queuedCount;
    private static volatile int segNow;
    private static volatile long firstAudioMs = 0; // 本任务 append→首声 延迟
    private static volatile long startedMs = 0;

    /** 采样率回退：引擎未报时按 melo 常见 44100 兜（streamPrepare 已加载引擎，实际总会给真值）。 */
    private static final int FALLBACK_SR = 22050;
    /** 静音判定阈值（float PCM 线性幅值）。 */
    private static final float SILENCE_TH = 0.01f;
    /** 段首保留的最短静音（样本数）：~20ms，避免削掉辅音起始。 */
    private static final int HEAD_KEEP = 400;
    /** 段尾保留的最短静音（样本数）：~80ms 接缝自然停顿。 */
    private static final int TAIL_KEEP = 1600;
    /** 淡入/淡出长度（样本数，~5ms @22k）。 */
    private static final int FADE = 110;

    private SpeechStreamPlayer() {}

    // ===================== 纯函数（JVM 可测） =====================

    /** float PCM → 16bit LE mono 字节。 */
    public static byte[] floatToPcm16(float[] samples, int off, int len) {
        byte[] out = new byte[len * 2];
        for (int i = 0; i < len; i++) {
            float v = samples[off + i];
            if (v > 1f) v = 1f;
            if (v < -1f) v = -1f;
            int s = (int) (v * 32767f);
            out[i * 2] = (byte) (s & 0xff);
            out[i * 2 + 1] = (byte) ((s >> 8) & 0xff);
        }
        return out;
    }

    /** 段首静音起点：第一个非静音样本位前留 HEAD_KEEP/2（全静音 → -1，原样播）。 */
    public static int headTrimStart(float[] s) {
        for (int i = 0; i < s.length; i++) {
            if (Math.abs(s[i]) > SILENCE_TH) return Math.max(0, i - HEAD_KEEP / 2);
        }
        return -1;
    }

    /** 段尾静音终点：最后一个非静音样本位 + TAIL_KEEP（不越界；全静音 → -1）。 */
    public static int tailTrimEnd(float[] s) {
        for (int i = s.length - 1; i >= 0; i--) {
            if (Math.abs(s[i]) > SILENCE_TH) {
                return Math.min(s.length, i + 1 + TAIL_KEEP);
            }
        }
        return -1;
    }

    /** 原地线性淡入（前 n 样本）。 */
    public static void fadeIn(float[] s, int n) {
        for (int i = 0; i < n && i < s.length; i++) s[i] *= (float) i / n;
    }

    /** 原地线性淡出（末 n 样本）。 */
    public static void fadeOut(float[] s, int n) {
        int len = s.length;
        for (int i = 0; i < n && i < len; i++) s[len - 1 - i] *= (float) i / n;
    }

    // ===================== 对外 API（SpeechServer 调） =====================

    /**
     * 追加一段（带代次）。epoch 与当前不同 → 停旧起新（原子顶掉，免 JS 侧 stop/append 竞态）；
     * 相同且在播 → 入队接续；相同但已停 → 起新任务。立即返回。
     */
    public static String append(Context c, long epoch, String seg, int sid, float speed) {
        String t = seg == null ? "" : seg.trim();
        if (t.length() == 0) return "{\"ok\":false,\"error\":\"empty\"}";
        // vc273: 每段对账日志——与 JS 侧 push 序列比对，丢段现场一眼定位在哪一层
        try {
            android.util.Log.i("PoTts", "stream append epoch=" + epoch + " len=" + t.length()
                    + " head=" + t.substring(0, Math.min(8, t.length())));
        } catch (Throwable ignore) {}
        synchronized (LOCK) {
            boolean newSeq = epoch != curEpoch;
            if (!newSeq && playing && worker != null) {
                worker.push(t);
                // vc274: 入队路由日志——与 "stream append epoch=" 成对，丢段时能分清
                // 是「JS 没推过来」还是「推到了却排错队/被顶掉」
                android.util.Log.i("PoTts", "stream route=queue epoch=" + epoch
                        + " queued=" + queuedCount);
                return "{\"ok\":true,\"queued\":" + queuedCount + "}";
            }
            // 新代次或已停：打断旧的（若有残余），起新 worker
            boolean hadWorker = worker != null;
            boolean wasPlaying = playing;
            stopLocked();
            curEpoch = epoch;
            jobSeq++;
            android.util.Log.i("PoTts", "stream route=new epoch=" + epoch
                    + " hadWorker=" + hadWorker + " wasPlaying=" + wasPlaying
                    + " job=" + jobSeq);
            Worker w = new Worker(c.getApplicationContext(), t, sid, speed, jobSeq);
            worker = w;
            playing = true;
            queuedCount = 1;
            segNow = 0;
            startedMs = System.currentTimeMillis();
            firstAudioMs = 0;
            Thread th = new Thread(w, "vc257-tts-stream");
            th.start();
            return "{\"ok\":true,\"queued\":1,\"epoch\":" + epoch + "}";
        }
    }

    /** 打断：目标 ≤300ms。 */
    public static void stop() {
        synchronized (LOCK) {
            stopLocked();
        }
    }

    private static void stopLocked() {
        Worker w = worker;
        worker = null;
        playing = false;
        queuedCount = 0;
        if (w != null) { w.abort(); w.releaseTrack(); }
    }

    public static String statusJson() {
        synchronized (LOCK) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"playing\":").append(playing)
              .append(",\"queued\":").append(queuedCount)
              .append(",\"seg\":").append(segNow)
              .append(",\"job\":").append(jobSeq);
            if (playing && firstAudioMs > 0) {
                sb.append(",\"first_audio_ms\":").append(firstAudioMs - startedMs);
            }
            sb.append(",\"epoch\":").append(curEpoch);
            sb.append(",\"proto\":\"vc257-stream1\"}");
            return sb.toString();
        }
    }

    public static boolean playing() {
        return playing;
    }

    // ===================== worker =====================

    /** 播报任务：named static（d8 硬约束），逐段「合成流 → AudioTrack」。 */
    private static final class Worker implements Runnable, SpeechTts.PcmSink {
        private final Context ctx;
        private final int sid;
        private final float speed;
        private final int seq;
        private final AtomicBoolean abort = new AtomicBoolean(false);
        private final ConcurrentLinkedQueue<String> pend = new ConcurrentLinkedQueue<String>();
        private volatile int pendCount;
        // 段尾留白缓冲：段内最后一块先扣住，段末裁尾后一起放行
        private float[] held;
        private boolean headDone;
        /** 已写入 AudioTrack 的总帧数（mono，1 样本=1 帧），用于 drain 判定。 */
        private long writtenFrames;
        /** 本轮 drain 等待起点（0=不在等）。 */
        private long drainSince;
        /** vc275: 队空后播放头停滞判定（underrun 后 playbackHead 冻结/回卷，不能只等 head>=written）。 */
        private long lastHead = -1;
        private long lastHeadMs = 0;
        /** vc260: 轨道归 worker 私有——旧 worker 收尾时绝不碰新 worker 的轨道。 */
        private AudioTrack tr;

        Worker(Context c, String firstSeg, int sid, float speed, int seq) {
            this.ctx = c;
            this.sid = sid;
            this.speed = speed;
            this.seq = seq;
            this.pend.add(firstSeg);
            this.pendCount = 1;
        }

        void push(String seg) {
            pend.add(seg);
            pendCount++;
            queuedCount = pendCount;
        }

        void abort() {
            abort.set(true);
            synchronized (LOCK) { /* track 释放由 stopLocked 做 */ }
        }

        @Override public void onChunk(float[] samples) {
            if (abort.get() || samples == null || samples.length == 0) return;
            if (firstAudioMs == 0) {
                firstAudioMs = System.currentTimeMillis();
                android.util.Log.i("PoTts", "stream first-audio "
                        + (firstAudioMs - startedMs) + "ms after job start");
            }
            if (!headDone) {
                int st = headTrimStart(samples);
                headDone = true;
                if (st > 0) {
                    float[] cut = new float[samples.length - st];
                    System.arraycopy(samples, st, cut, 0, cut.length);
                    samples = cut;
                }
                fadeIn(samples, FADE);
            }
            // 尾块扣住（等下一段块或段末再裁尾）
            if (held != null && held.length > 0) emit(held);
            held = samples;
        }

        @Override public void onSegmentEnd() {
            float[] last = held;
            held = null;
            headDone = false;
            if (last != null && last.length > 0) {
                int te = tailTrimEnd(last);
                if (te >= 0 && te < last.length) {
                    float[] cut = new float[te];
                    System.arraycopy(last, 0, cut, 0, te);
                    last = cut;
                }
                if (last.length > FADE) fadeOut(last, FADE);
                if (!abort.get()) emit(last);
            }
        }

        /** 喂 AudioTrack；分片写（≤8192B/片）逐片查 abort，保证打断上限。 */
        private void emit(float[] samples) {
            AudioTrack t = tr;
            if (t == null || abort.get()) {
                // vc274: 旧实现静默 return = 丢音频无痕迹
                android.util.Log.w("PoTts", "stream emit drop track="
                        + (t == null ? "null" : "ok") + " abort=" + abort.get()
                        + " samples=" + samples.length);
                return;
            }
            byte[] pcm = floatToPcm16(samples, 0, samples.length);
            int off = 0;
            while (off < pcm.length) {
                if (abort.get()) return;
                int n = Math.min(8192, pcm.length - off);
                int w = t.write(pcm, off, n, AudioTrack.WRITE_BLOCKING);
                if (w < 0) {
                    // vc274: write<0 = 轨道死（设备切换/被抢），旧实现静默丢余下音频
                    android.util.Log.w("PoTts", "stream emit drop write=" + w
                            + " off=" + off + "/" + pcm.length);
                    return;
                }
                off += w;
            }
            writtenFrames += samples.length;
        }

        /** 缓冲里的数据是否已播完（playbackHead 追上写入位置，或队列已空且播放头停滞）。 */
        private boolean drained() {
            AudioTrack t = tr;
            if (t == null) return true;
            try {
                long head = t.getPlaybackHeadPosition();
                if (head >= writtenFrames) return true;
                // vc275: vc274 实测 epoch2 卡 drain_timeout 30s（written=13414 但 head 不到）——
                // underrun 后 playbackHead 会冻结/回卷。队空后 head 连续 400ms 不前进即算播完。
                long now = System.currentTimeMillis();
                if (head != lastHead) {
                    lastHead = head;
                    lastHeadMs = now;
                    return false;
                }
                return lastHeadMs != 0 && now - lastHeadMs > 400;
            } catch (Throwable ignore) {
                return true;
            }
        }

        @Override public void run() {
            try {
                int sr;
                try {
                    sr = SpeechTts.streamPrepare(ctx);
                } catch (Exception e) {
                    android.util.Log.w("PoTts", "stream prepare fail: " + e);
                    finish();
                    return;
                }
                synchronized (LOCK) {
                    if (seq != jobSeq || abort.get()) { finish(); return; }
                    tr = buildTrack(sr);
                }
                if (tr == null) { finish(); return; }
                tr.play();
                while (!abort.get()) {
                    String seg = pend.poll();
                    if (seg == null) {
                        // 队列空：等缓冲播完（期间新 append 仍会被本 worker 收走），
                        // drain 完才收工——直接退场会丢掉轨道里未播的音频（句中截断）。
                        // 上限 30s：上游断喂时兜底收工，不把任务挂死。
                        // vc260: 退场判定与 worker/playing 复位放同一把 LOCK —— 否则
                        // append 刚 push 完、worker 同时判定 drain 完退出，该段被永久丢。
                        boolean exit = false;
                        boolean timeoutExit = false;
                        synchronized (LOCK) {
                            if (!pend.isEmpty()) {
                                exit = false;
                                drainSince = 0;
                            } else {
                                boolean bufDone = (held == null && drained());
                                boolean timeout = drainSince != 0
                                        && System.currentTimeMillis() - drainSince > 30000;
                                if (bufDone || timeout) {
                                    timeoutExit = timeout && !bufDone;
                                    if (worker == this) {
                                        worker = null;
                                        playing = false;
                                        queuedCount = 0;
                                    }
                                    exit = true;
                                }
                            }
                        }
                        if (exit) {
                            // vc274: 退场原因入账（drained=播完才退；drain_timeout=缓冲头未追上）
                            android.util.Log.i("PoTts", "stream exit reason="
                                    + (timeoutExit ? "drain_timeout" : "drained")
                                    + " written=" + writtenFrames
                                    + " head=" + (tr != null ? tr.getPlaybackHeadPosition() : -1));
                            break;
                        }
                        if (drainSince == 0) drainSince = System.currentTimeMillis();
                        try { Thread.sleep(100); } catch (InterruptedException e) { break; }
                        continue;
                    }
                    drainSince = 0;
                    pendCount--;
                    queuedCount = pendCount;
                    segNow++;
                    try {
                        long seg0 = writtenFrames;
                        SpeechTts.streamSynthesize(ctx, seg, sid, speed, this, abort);
                        // vc274: 每段实写帧数对账——frames=0 但 stream ms= 有记录 = 合成成功但音频没进轨
                        android.util.Log.i("PoTts", "stream play seg=" + segNow
                                + " frames=" + (writtenFrames - seg0)
                                + " len=" + seg.length()
                                + " head=" + seg.substring(0, Math.min(8, seg.length())));
                    } catch (Throwable t) {
                        android.util.Log.w("PoTts", "stream seg fail: " + t);
                    }
                    if (abort.get()) break;
                }
            } catch (Throwable t) {
                android.util.Log.w("PoTts", "stream worker die: " + t);
            } finally {
                finish();
            }
        }

        private void finish() {
            synchronized (LOCK) {
                if (worker == this) {
                    worker = null;
                    playing = false;
                    queuedCount = 0;
                }
                // vc260: 只释放自己的轨道（旧 worker 收尾不得拆掉新 worker 的 tr）
                releaseTrackLocked();
            }
        }

        /** 释放本 worker 的 AudioTrack（幂等）。 */
        void releaseTrack() {
            synchronized (LOCK) { releaseTrackLocked(); }
        }

        private void releaseTrackLocked() {
            AudioTrack t = tr;
            tr = null;
            if (t != null) {
                try { t.pause(); } catch (Throwable ignore) {}
                try { t.flush(); } catch (Throwable ignore) {}
                try { t.stop(); } catch (Throwable ignore) {}
                try { t.release(); } catch (Throwable ignore) {}
            }
        }

        private AudioTrack buildTrack(int sr) {
            int rate = sr > 0 ? sr : FALLBACK_SR;
            int minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            // 缓冲给足 ~2s：吸收段间生成间隙（RTF>1 时靠它顶过接缝）
            int buf = Math.max(minBuf * 4, rate * 2 * 2);
            return new AudioTrack(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    new AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    buf, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
        }
    }
}
