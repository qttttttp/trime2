/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * LocalAsrEngine.java — trime2 本地 ASR 识别引擎（sherpa-onnx Java API）
 *
 * 支持三种离线模型（由 LocalModelManager 下载的本地文件驱动，不联网）：
 *   sensevoice       OfflineRecognizer + OfflineSenseVoiceModelConfig
 *   paraformer       OfflineRecognizer + OfflineModelConfig.setTeleSpeech（TeleSpeech CTC 中文非流式）
 *   zipformer        OfflineRecognizer + OfflineModelConfig.setFireRedAsrCtc（FireRed ASR CTC 中英非流式）
 *   zipformer_stream OnlineRecognizer + OnlineTransducerModelConfig（X-ASR-480ms 流式）
 *
 * 线程模型：
 *   - recognize() 立即返回，识别在 "asr-local-recognize" 后台线程执行；
 *   - 回调 AiClient.AiCallback 复用现有 Speech 链路（onSuccess/onFailure），
 *     onSuccess 回主线程，由 Speech.deliverResult 处理简繁转换与上屏。
 *   - 模型常驻缓存（ recognizer 只创建一次），卸载策略由 releaseIfIdle() 控制。
 *
 * 音频：输入 16kHz/mono/PCM16 的 WAV byte[]（来自 AudioRecorderHelper.stopRecord()）。
 */
package com.osfans.trime.speech;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Handler;
import android.os.Looper;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrCtcModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import com.osfans.trime.AiClient;

import java.io.File;
import java.util.Arrays;

public final class LocalAsrEngine {
    private static final String TAG = "LocalAsr";
    private static final int SAMPLE_RATE = 16000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 缓存的 recognizer：模型加载几百 ms～数秒，只做一次 */
    private static OfflineRecognizer sOffline;
    private static OnlineRecognizer sOnline;
    private static String sLoadedId;
    private static boolean sLoadedStream;
    private static long sLastUseMs;

    private LocalAsrEngine() {}

    /** 是否支持本地识别（依赖 AAR 是否打入）；用类存在性判断，缺库时不影响其它引擎 */
    public static boolean available() {
        try {
            Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 异步识别。回调 onSuccess(String) / onFailure(Exception)，与 AiClient.AiCallback 完全兼容。
     */
    public static void recognize(final Context ctx, final String modelId, final byte[] wav,
                                 final AiClient.AiCallback cb) {
        new Thread(() -> {
            try {
                String text = recognizeSync(ctx, modelId, wav);
                if (text == null) throw new IllegalStateException("识别结果为空");
                MAIN.post(() -> { if (cb != null) cb.onSuccess(text); });
            } catch (final Throwable e) {
                android.util.Log.w(TAG, "recognize failed", e);
                MAIN.post(() -> { if (cb != null) cb.onFailure(new Exception(e)); });
            }
        }, "asr-local-recognize").start();
    }

    /** 同步识别（供内部与测试使用）；必须在后台线程调用 */
    private static String recognizeSync(Context ctx, String modelId, byte[] wav) throws Exception {
        LocalModelManager.ModelSpec spec = LocalModelManager.find(modelId);
        if (spec == null) throw new IllegalArgumentException("未知本地模型: " + modelId);
        if (!LocalModelManager.isReady(ctx, modelId))
            throw new IllegalStateException("模型未下载或未就绪: " + spec.label);

        float[] samples = wavToFloat(wav);
        // 静音处理：用能量 VAD 找出有效语音区间，只把这一段送进模型。
        // 首尾静音不参与推理能明显减少幻觉；整段没说话则直接提示，根本不进 native。
        int[] bounds = SilenceGate.speechBounds(samples);
        if (bounds == null) throw new IllegalStateException("没听到声音，请靠近麦克风再说一次");
        if (bounds[0] > 0 || bounds[1] < samples.length) {
            samples = Arrays.copyOfRange(samples, bounds[0], bounds[1]);
        }
        if (samples.length < SAMPLE_RATE / 10) throw new IllegalStateException("录音太短");

        if (spec.streaming) return recognizeOnline(ctx, modelId, samples);
        return recognizeOffline(ctx, modelId, samples);
    }

    private static String recognizeOffline(Context ctx, String id, float[] samples) {
        ensureOffline(ctx, id);
        OfflineStream stream = sOffline.createStream();
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE);
            sOffline.decode(stream);
            String text = sOffline.getResult(stream).getText();
            sLastUseMs = System.currentTimeMillis();
            return text == null ? "" : text.trim();
        } finally {
            try { stream.release(); } catch (Throwable ignored) {}
        }
    }

    private static String recognizeOnline(Context ctx, String id, float[] samples) {
        ensureOnline(ctx, id);
        OnlineStream stream = sOnline.createStream("");
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE);
            int guard = 0;
            while (sOnline.isReady(stream) && guard++ < 10000) sOnline.decode(stream);
            String text = sOnline.getResult(stream).getText();
            sLastUseMs = System.currentTimeMillis();
            return text == null ? "" : text.trim();
        } finally {
            try { stream.release(); } catch (Throwable ignored) {}
        }
    }

    /** 模型切换或首次使用时重建 recognizer； recognizer 内部持有 native 资源，必须 release */
    private static synchronized void ensureOffline(Context ctx, String id) {
        if (sOffline != null && !sLoadedStream && id.equals(sLoadedId)) return;
        releaseAll();
        File dir = LocalModelManager.modelDir(ctx, id);
        File tokens = LocalModelManager.tokensFile(ctx, id);
        File model = LocalModelManager.modelFile(ctx, id);
        // 预检：文件缺失/不可读时抛 Java 异常（可被 recognize 的 catch 捕获并提示），
        // 而不是让 sherpa-onnx 在 native 层直接 exit 杀掉整个进程。
        requireReadable(tokens, "tokens.txt");
        requireReadable(model, "model.onnx");

        // sherpa-onnx AAR 打包 kotlin-api：config 为 data class（Java 侧无参构造 + setter），
        // 识别器构造器需 AssetManager，没有 builder()。
        OfflineModelConfig mb = new OfflineModelConfig();
        mb.setTokens(tokens.getAbsolutePath());
        mb.setNumThreads(2);
        mb.setProvider("cpu");
        if ("sensevoice".equals(id)) {
            OfflineSenseVoiceModelConfig sv = new OfflineSenseVoiceModelConfig();
            sv.setModel(model.getAbsolutePath());
            sv.setLanguage("auto");
            sv.setUseInverseTextNormalization(true);
            mb.setSenseVoice(sv);
        } else if ("paraformer".equals(id)) {
            mb.setTeleSpeech(model.getAbsolutePath());
        } else {
            OfflineFireRedAsrCtcModelConfig fr = new OfflineFireRedAsrCtcModelConfig();
            fr.setModel(model.getAbsolutePath());
            mb.setFireRedAsrCtc(fr);
        }
        FeatureConfig feat = new FeatureConfig();
        feat.setSampleRate(SAMPLE_RATE);
        feat.setFeatureDim(80);
        OfflineRecognizerConfig cfg = new OfflineRecognizerConfig();
        cfg.setFeatConfig(feat);
        cfg.setModelConfig(mb);
        cfg.setDecodingMethod("greedy_search");
        // 关键：模型文件位于内部存储（绝对路径），AssetManager 必须传 null。
        // 若传 ctx.getAssets()，sherpa-onnx 会走 AAssetManager 分支去读绝对路径，
        // 读失败后在 native 层执行 FATAL 退出（日志：Read binary file ... failed），
        // 整个输入法进程直接被杀，Java 的 try-catch 完全拦不住。
        sOffline = new OfflineRecognizer((AssetManager) null, cfg);
        sLoadedId = id; sLoadedStream = false; sLastUseMs = System.currentTimeMillis();
    }

    private static synchronized void ensureOnline(Context ctx, String id) {
        if (sOnline != null && sLoadedStream && id.equals(sLoadedId)) return;
        releaseAll();
        File dir = LocalModelManager.modelDir(ctx, id);
        File tokens = LocalModelManager.tokensFile(ctx, id);
        requireReadable(tokens, "tokens.txt");
        requireReadable(LocalModelManager.encoderFile(ctx, id), "encoder.onnx");
        requireReadable(LocalModelManager.decoderFile(ctx, id), "decoder.onnx");
        requireReadable(LocalModelManager.joinerFile(ctx, id), "joiner.onnx");
        OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
        transducer.setEncoder(LocalModelManager.encoderFile(ctx, id).getAbsolutePath());
        transducer.setDecoder(LocalModelManager.decoderFile(ctx, id).getAbsolutePath());
        transducer.setJoiner(LocalModelManager.joinerFile(ctx, id).getAbsolutePath());
        OnlineModelConfig modelConfig = new OnlineModelConfig();
        modelConfig.setTransducer(transducer);
        modelConfig.setTokens(tokens.getAbsolutePath());
        modelConfig.setNumThreads(2);
        modelConfig.setProvider("cpu");
        modelConfig.setModelType("zipformer2");
        FeatureConfig feat2 = new FeatureConfig();
        feat2.setSampleRate(SAMPLE_RATE);
        feat2.setFeatureDim(80);
        OnlineRecognizerConfig cfg = new OnlineRecognizerConfig();
        cfg.setFeatConfig(feat2);
        cfg.setModelConfig(modelConfig);
        cfg.setDecodingMethod("greedy_search");
        cfg.setEnableEndpoint(true);
        // 同 ensureOffline：模型在内部存储，AssetManager 必须为 null，否则 native 层致命退出
        sOnline = new OnlineRecognizer((AssetManager) null, cfg);
        sLoadedId = id; sLoadedStream = true; sLastUseMs = System.currentTimeMillis();
    }

    /**
     * 加载前校验模型文件可读。
     * sherpa-onnx 读文件失败会在 native 层直接 FATAL 退出（SIGABRT/exit），
     * Java 的 try-catch 拦不住，表现为"松手瞬间输入法闪退"。
     * 因此必须在进入 native 之前拦下来，抛普通 Java 异常交给上层提示。
     */
    private static void requireReadable(File f, String what) {
        if (f == null || !f.isFile() || !f.canRead() || f.length() <= 0) {
            throw new IllegalStateException("模型文件缺失或不可读: " + what
                    + " (" + (f == null ? "null" : f.getAbsolutePath()) + ")");
        }
    }

    /** 空闲卸载：由 TrimeService.onWindowHidden 或设置调用，传空闲分钟数（<=0 表示不卸载） */
    public static synchronized void releaseIfIdle(int idleMinutes) {
        if (idleMinutes <= 0) return;
        if (sOffline == null && sOnline == null) return;
        if (System.currentTimeMillis() - sLastUseMs < idleMinutes * 60_000L) return;
        releaseAll();
    }

    public static synchronized void releaseAll() {
        try { if (sOffline != null) sOffline.release(); } catch (Throwable ignored) {}
        try { if (sOnline != null) sOnline.release(); } catch (Throwable ignored) {}
        sOffline = null; sOnline = null; sLoadedId = null; sLoadedStream = false;
    }

    /** WAV byte[] -> float[]（16kHz/mono/PCM16），自动跳过 RIFF 头，兼容无头裸 PCM */
    private static float[] wavToFloat(byte[] wav) {
        if (wav == null || wav.length == 0) return new float[0];
        int offset = 0;
        if (wav.length >= 44 &&
                wav[0] == 'R' && wav[1] == 'I' && wav[2] == 'F' && wav[3] == 'F') {
            // 简单解析 data chunk：从 12 开始遍历 chunk
            int p = 12;
            while (p + 8 <= wav.length) {
                String fourcc = new String(wav, p, 4, java.nio.charset.StandardCharsets.US_ASCII);
                int size = le32(wav, p + 4);
                if ("data".equals(fourcc)) { offset = p + 8; break; }
                p += 8 + size + (size & 1);
            }
            if (offset == 0) offset = 44;
        }
        int n = (wav.length - offset) / 2;
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            int lo = wav[offset + i * 2] & 0xff;
            int hi = wav[offset + i * 2 + 1] & 0xff;
            short s = (short) ((hi << 8) | lo);
            out[i] = s / 32768.0f;
        }
        return out;
    }

    private static int le32(byte[] b, int p) {
        return (b[p] & 0xff) | ((b[p + 1] & 0xff) << 8)
                | ((b[p + 2] & 0xff) << 16) | ((b[p + 3] & 0xff) << 24);
    }
}
