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

    private static final double MIN_RMS = 0.010;   // ≈ -40 dBFS
    private static final double MAX_RMS = 0.060;
    private static final double NOISE_RATIO = 2.4;
    /** 一直没开口时的兜底时长，避免误触后无限录音 */
    private static final int NO_SPEECH_LIMIT_MS = 5000;

    private final int silenceTimeoutMs;
    private final boolean realtime;

    private double noiseFloor = 0.004;
    private int silenceMs;
    private int voicedMs;
    private int totalMs;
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

    private boolean step(double rms, int ms) {
        boolean voice = rms >= threshold();
        totalMs += ms;
        if (voice) {
            voicedMs += ms;
            silenceMs = 0;
            started = true;
        } else {
            // 只在非语音帧跟踪底噪，避免把说话声算进噪声
            noiseFloor = noiseFloor * 0.97 + Math.min(rms, MAX_RMS) * 0.03;
            if (started) silenceMs += ms;
        }
        if (!realtime) return false;
        if (silenceTimeoutMs > 0 && started && silenceMs >= silenceTimeoutMs) return true;
        return !started && totalMs >= NO_SPEECH_LIMIT_MS;
    }

    private double threshold() {
        return Math.min(MAX_RMS, Math.max(noiseFloor * NOISE_RATIO, MIN_RMS));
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

        int first = -1;
        int last = -1;
        int voicedFrames = 0;
        for (int i = 0; i < frames; i++) {
            if (rms[i] >= threshold) {
                if (first < 0) first = i;
                last = i;
                voicedFrames++;
            }
        }
        if (first < 0 || voicedFrames * FRAME_MS < MIN_SPEECH_MS) return null;

        int pad = 6; // 前后各留 120ms，避免把字头字尾削掉
        int start = Math.max(0, (first - pad) * FRAME_SAMPLES);
        int end = Math.min(n, (last + 1 + pad) * FRAME_SAMPLES);
        return new int[]{start, end};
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
