/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * SilenceGate.java — 轻量能量 VAD（不依赖额外模型、不联网）
 *
 * 三个用途：
 *   1) 录音中实时判停：说完话静音超过设定时长（默认 1.5s）自动结束录音；
 *   2) 识别前裁剪：去掉整段音频首尾的静音，只把有效语音送进 sherpa-onnx，
 *      减少静音段的幻觉输出；
 *   3) 空录音判定：整段没有足够时长的有效语音 → 视为"没听到"，不发识别。
 *
 * 音频约定：16kHz / 单声道 / PCM16。
 * 阈值策略：以帧 RMS 为特征，底噪取整段能量的低分位（或实时缓慢跟踪），
 * 判定阈值 = max(底噪 × 2.4, 下限)，并加上限，避免把持续噪声当成语音。
 */
package com.osfans.trime.speech;

/** 能量型静音检测器 */
public final class SilenceGate {

    public static final int SAMPLE_RATE = 16000;
    /** 分析帧长：20ms */
    public static final int FRAME_MS = 20;
    public static final int FRAME_SAMPLES = SAMPLE_RATE / 1000 * FRAME_MS; // 320
    /** 有效语音最短时长，短于此视为没听到 */
    public static final int MIN_SPEECH_MS = 180;

    private static final double MIN_RMS = 0.0035;  // ≈ -49 dBFS，小声/远场说话的常见电平
    /** 已经在说话时的维持门槛：比进入门槛低一大截，字与字之间的换气不再算静音 */
    private static final double HOLD_RMS = 0.0022; // ≈ -53 dBFS
    private static final double MAX_RMS = 0.060;
    private static final double NOISE_RATIO = 3.0;
    /** 宽松判定时，整段峰值低于此值就认为确实没说话 */
    private static final double MIN_AUDIBLE_RMS = 0.004;
    /** 底噪跟踪上限：环境再吵也不能把进入门槛抬到听不见小声说话的程度 */
    private static final double MAX_NOISE_FLOOR = 0.0030;
    /**
     * 启动宽限：开始录音时会顺带录到"开始"提示音、按键声和手指摩擦声，
     * 这些声音足够响，会立刻把 started 置真、提前开始静音倒计时，
     * 用户还没开口就被判成"说完静音"而结束。宽限期内的帧不参与判停。
     */
    private static final int STARTUP_GRACE_MS = 350;
    /** 连续这么久的语音才算"开始说话"，避免单帧噪声尖峰启动倒计时 */
    private static final int VOICE_CONFIRM_MS = 60;
    /** 至少说过这么久的语音才允许"静音自动结束"，防止一声响动就进倒计时 */
    private static final int MIN_VOICED_FOR_STOP_MS = 240;
    /** 一直没开口时的兜底时长，避免误触后无限录音 */
    private static final int NO_SPEECH_LIMIT_MS = 8000;

    private final int silenceTimeoutMs;
    private final boolean realtime;

    private double noiseFloor = 0.0015;
    private int silenceMs;
    private int voicedMs;
    private int totalMs;
    /** 连续语音时长，未达 VOICE_CONFIRM_MS 前不算 started */
    private int voiceRunMs;
    private boolean started;

    /**
     * @param silenceTimeoutMs 说话后静音多久自动结束；<=0 表示不判停
     * @param realtime         实时模式（录音中）；false 仅用于统计
     */
    public SilenceGate(int silenceTimeoutMs, boolean realtime) {
        this.silenceTimeoutMs = silenceTimeoutMs;
        this.realtime = realtime;
    }

    /**
     * 实时模式喂一段 PCM。
     *
     * @return true 表示应结束录音（静音超时，或一直没开口超过兜底时长）
     */
    public boolean feed(short[] pcm, int length) {
        if (pcm == null || length <= 0) return false;
        int limit = Math.min(length, pcm.length);
        int frames = limit / FRAME_SAMPLES;
        for (int f = 0; f < frames; f++) {
            double rms = rmsOfShort(pcm, f * FRAME_SAMPLES, FRAME_SAMPLES);
            if (step(rms, FRAME_MS)) return true;
        }
        return false;
    }

    /** 累计到当前是否已经"说过话" */
    public boolean hasSpeech() {
        return voicedMs >= MIN_SPEECH_MS;
    }

    public int getVoicedMs() {
        return voicedMs;
    }

    /** 已累计的静音时长（毫秒），用于结束前的日志与判定 */
    public int getSilenceMs() {
        return silenceMs;
    }

    /**
     * 静音倒计时剩余毫秒：时限 - 已静音时长。
     * 还没开口（silenceMs 一直为 0）时返回满值，界面上数字正好显示"总时长"。
     * 配置为不判停（silenceTimeoutMs <= 0）时返回 -1，表示没有倒计时。
     */
    public int getRemainMs() {
        if (silenceTimeoutMs <= 0) return -1;
        int r = silenceTimeoutMs - silenceMs;
        return r < 0 ? 0 : r;
    }

    /** 当前生效的门槛，便于把判停过程打到日志里复现问题 */
    public double getThreshold() {
        return started ? holdThreshold() : enterThreshold();
    }

    public double getNoiseFloor() {
        return noiseFloor;
    }

    public boolean isStarted() {
        return started;
    }

    private boolean step(double rms, int ms) {
        totalMs += ms;

        // 启动宽限：提示音/按键声会被一起录进来，这段时间既不算语音也不算静音，
        // 只顺手把底噪往低处带一点。
        if (realtime && totalMs <= STARTUP_GRACE_MS) {
            if (rms < noiseFloor) noiseFloor = Math.max(MIN_RMS * 0.3, rms);
            return false;
        }

        // 双门槛（滞回）：开口用高门槛，已经在说时用低门槛维持，
        // 这样说话中间的短停顿不会被误判成静音，静音倒计时才不会被"偷跑"。
        boolean voice = rms >= (started ? holdThreshold() : enterThreshold());

        if (voice) {
            voicedMs += ms;
            voiceRunMs += ms;
            silenceMs = 0;
            if (!started && voiceRunMs >= VOICE_CONFIRM_MS) started = true;
        } else {
            voiceRunMs = 0;
            // 底噪慢升快降：说话间隙的气流声若把底噪抬上去，门槛会跟着涨，
            // 结果是越说越容易判成静音（正反馈），所以向上只允许极小步长。
            double target = Math.min(rms, MAX_NOISE_FLOOR);
            if (target < noiseFloor) {
                noiseFloor += (target - noiseFloor) * 0.05;
            } else {
                noiseFloor += (target - noiseFloor) * 0.002;
            }
            if (started) silenceMs += ms;
        }

        if (!realtime) return false;
        if (silenceTimeoutMs > 0 && started && voicedMs >= MIN_VOICED_FOR_STOP_MS
                && silenceMs >= silenceTimeoutMs) return true;
        return !started && totalMs >= NO_SPEECH_LIMIT_MS;
    }

    /** 进入语音的门槛 */
    private double enterThreshold() {
        return Math.min(MAX_RMS, Math.max(noiseFloor * NOISE_RATIO, MIN_RMS));
    }

    /** 维持语音的门槛：不低于 HOLD_RMS，也不超过进入门槛 */
    private double holdThreshold() {
        double enter = enterThreshold();
        return Math.min(enter, Math.max(HOLD_RMS, enter * 0.55));
    }

    /**
     * 判断一段 PCM16LE 录音里是否真的有人说话。
     *
     * <p>纯静音、稳定的环境噪声（空调、风扇、键盘底噪）都返回 false。用来在送识别前
     * 拦掉"按住没说话"：SenseVoice / Whisper 这类模型在静音输入上会幻觉出
     * "Yeah."、"Thank you." 之类的短句，直接上屏很莫名其妙。
     *
     * <p>与 {@link #speechBounds(float[])} 的区别：这里<b>不做</b> peak*0.2 的宽松回退。
     * 那个回退是为了保住小声说话，但对稳定噪声会把整段噪声判成语音。
     *
     * @param pcm PCM16LE，16kHz 单声道
     */
    public static boolean hasSpeechPcm16(byte[] pcm) {
        if (pcm == null) return false;
        int frames = pcm.length / 2 / FRAME_SAMPLES;
        // 不到 120ms 的录音不可能是完整一句话，直接当没说话
        if (frames * FRAME_MS < 120) return false;

        double[] rms = new double[frames];
        for (int i = 0; i < frames; i++) {
            rms[i] = rmsOfShortLE(pcm, i * FRAME_SAMPLES, FRAME_SAMPLES);
        }
        double[] sorted = rms.clone();
        java.util.Arrays.sort(sorted);
        // 底噪取 20 分位：正常说话时停顿/换气占多数，这个值接近真实底噪
        double noise = sorted[Math.max(0, (int) (frames * 0.2) - 1)];
        double threshold = Math.min(MAX_RMS, Math.max(noise * 2.5, MIN_RMS));

        int voiced = 0, run = 0, best = 0;
        for (int i = 0; i < frames; i++) {
            if (rms[i] >= threshold) {
                voiced++;
                run++;
                if (run > best) best = run;
            } else {
                run = 0;
            }
        }
        // 累计够 120ms，且有一段连续 40ms 以上：排除单帧的咔哒、碰麦声
        return voiced * FRAME_MS >= 120 && best * FRAME_MS >= 40;
    }

    private static double rmsOfShortLE(byte[] pcm, int offset, int length) {
        double sum = 0;
        for (int i = 0; i < length; i++) {
            int idx = (offset + i) * 2;
            short v = (short) ((pcm[idx] & 0xff) | ((pcm[idx + 1] & 0xff) << 8));
            double x = v / 32768.0;
            sum += x * x;
        }
        return Math.sqrt(sum / length);
    }

    /**
     * 计算整段音频的有效语音区间。
     *
     * @param samples -1..1 的浮点采样
     * @return {startSample, endSample}；没有足够语音时返回 null
     */
    public static int[] speechBounds(float[] samples) {
        if (samples == null || samples.length < FRAME_SAMPLES * 2) return null;
        int n = samples.length;
        int frames = n / FRAME_SAMPLES;
        double[] rms = new double[frames];
        for (int i = 0; i < frames; i++) {
            rms[i] = rmsOfFloat(samples, i * FRAME_SAMPLES, FRAME_SAMPLES);
        }
        // 底噪取能量的低分位，比平均值更抗"整段都在说话"的场景
        double[] sorted = rms.clone();
        java.util.Arrays.sort(sorted);
        double noise = sorted[Math.max(0, (int) (frames * 0.2) - 1)];
        double threshold = Math.min(MAX_RMS, Math.max(noise * NOISE_RATIO, MIN_RMS));

        int[] span = scan(rms, threshold);
        if (span == null) {
            // 小声 / 离麦克风远：绝对阈值会把整段判成静音，
            // 这时改用相对峰值的宽松阈值再找一次，避免直接丢掉有效语音。
            double peak = sorted[frames - 1];
            if (peak < MIN_AUDIBLE_RMS) return null;
            double relaxed = Math.min(MAX_RMS, Math.max(peak * 0.20, MIN_AUDIBLE_RMS));
            span = scan(rms, relaxed);
        }
        if (span == null) return null;

        int pad = 6; // 前后各留 120ms，避免把字头字尾削掉
        int start = Math.max(0, (span[0] - pad) * FRAME_SAMPLES);
        int end = Math.min(n, (span[1] + 1 + pad) * FRAME_SAMPLES);
        return new int[]{start, end};
    }

    /** 按给定阈值扫出第一帧和最后一帧语音；有效语音不足 MIN_SPEECH_MS 返回 null */
    private static int[] scan(double[] rms, double threshold) {
        int first = -1;
        int last = -1;
        int voicedFrames = 0;
        for (int i = 0; i < rms.length; i++) {
            if (rms[i] >= threshold) {
                if (first < 0) first = i;
                last = i;
                voicedFrames++;
            }
        }
        if (first < 0 || voicedFrames * FRAME_MS < MIN_SPEECH_MS) return null;
        return new int[]{first, last};
    }

    private static double rmsOfShort(short[] x, int offset, int length) {
        double sum = 0;
        for (int i = 0; i < length; i++) {
            double v = x[offset + i] / 32768.0;
            sum += v * v;
        }
        return Math.sqrt(sum / length);
    }

    private static double rmsOfFloat(float[] x, int offset, int length) {
        double sum = 0;
        for (int i = 0; i < length; i++) {
            double v = x[offset + i];
            sum += v * v;
        }
        return Math.sqrt(sum / length);
    }
}
