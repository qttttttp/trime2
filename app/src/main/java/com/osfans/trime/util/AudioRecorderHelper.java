package com.osfans.trime.util;

import android.Manifest;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.app.ActivityCompat;

import com.androlua.LuaApplication;
import com.osfans.trime.speech.SilenceGate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class AudioRecorderHelper {

    private static final String TAG = "AudioRecorderHelper";

    private volatile AudioRecord audioRecord;
    private volatile boolean isRecording;
    /** 是否真正开始过录音（区分"从未开始"和"录音线程已自行结束"） */
    private volatile boolean started;

    private final int sampleRate = 16000;
    private final int channelConfig = AudioFormat.CHANNEL_IN_MONO;
    private final int audioFormat = AudioFormat.ENCODING_PCM_16BIT;

    private int bufferSize;
    private ByteArrayOutputStream outputStream;
    private volatile Thread recordThread;

    /** 说完话静音多久自动结束（毫秒）；<=0 关闭。每次 startRecord 前由调用方刷新 */
    private volatile int silenceTimeoutMs;
    /** 单次录音最长时长（毫秒）；<=0 不限制。点击式抬手不停时的安全网 */
    private final int maxDurationMs;
    /** 静音自动结束时回调（回到主线程） */
    private volatile Runnable onSilenceStop;
    /**
     * 最近一次录音里是否真的有人说话（整段能量分析，增益后判定）。
     * 纯静音 / 稳定环境噪声为 false —— 调用方据此跳过识别，
     * 避免 SenseVoice 之类在静音上幻觉出 "Yeah."。
     */
    private volatile boolean lastHadSpeech;

    /**
     * 录音过程中的状态回调（r27.223）：把"是否已开口 + 静音倒计时剩余毫秒"交给界面，
     * 用于在浮动提示里画倒计时数字。回调已切到主线程，直接操作 View 即可。
     */
    public interface StatusListener {
        void onStatus(boolean started, int remainMs);
    }

    private volatile StatusListener statusListener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public void setOnStatus(StatusListener l) {
        this.statusListener = l;
    }

    public AudioRecorderHelper() {
        this(0, 0);
    }

    public AudioRecorderHelper(int silenceTimeoutMs) {
        this(silenceTimeoutMs, 0);
    }

    public AudioRecorderHelper(int silenceTimeoutMs, int maxDurationMs) {
        this.silenceTimeoutMs = silenceTimeoutMs;
        this.maxDurationMs = maxDurationMs;
        // 获取最小缓冲区大小
        int minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat);
        if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
            minBufferSize = sampleRate * 2; // 兜底大小
        }
        // 放大缓冲区（通常建议 2~4 倍以防爆音）
        bufferSize = minBufferSize * 2;

        if (ActivityCompat.checkSelfPermission(LuaApplication.getInstance(), Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "缺少 RECORD_AUDIO 权限");
            return;
        }

        // 推荐使用 VOICE_RECOGNITION 兼容性更好、杂音更少
        audioRecord = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize);

        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord 初始化失败！");
        }
    }

    /** 设置静音自动结束回调（在主线程执行） */
    public void setOnSilenceStop(Runnable r) {
        this.onSilenceStop = r;
    }

    /**
     * 刷新静音判停时长。
     * 之前这个值在构造时就被 final 固定，用户在设置里改成 3 秒后仍按 1.5 秒结束，
     * 表现为"没到设定的静音时间就结束了"。现在每次录音前重新读一次。
     */
    public void setSilenceTimeoutMs(int ms) {
        this.silenceTimeoutMs = ms;
    }

    /**
     * 开始录音
     */
    public void startRecord() {
        if (isRecording || audioRecord == null) {
            return;
        }

        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord 未初始化，无法开始录音");
            return;
        }

        outputStream = new ByteArrayOutputStream();
        lastHadSpeech = false;

        try {
            audioRecord.startRecording();
            isRecording = true;
            started = true;
        } catch (Exception e) {
            e.printStackTrace();
            isRecording = false;
            return;
        }

        recordThread = new Thread(() -> {
            // 使用 short 数组读取 16bit 音频，避免字节对齐问题引起的爆音
            short[] shortBuffer = new short[bufferSize / 2];
            // 实时静音判停：说完静音超过设定时长就自己收尾，不必等用户松手
            final int silenceMs = silenceTimeoutMs;
            SilenceGate gate = silenceMs > 0 ? new SilenceGate(silenceMs, true) : null;
            if (gate != null) Log.i(TAG, "静音判停开启：" + silenceMs + "ms");
            long totalSamples = 0;
            long lastStatusAt = 0;

            while (isRecording) {
                // 每轮取一次局部引用：release()/cancelRecording() 可能在主线程把字段置空，
                // 直接读字段会在 read 前抛 NPE（安卓 9 隐藏键盘时的高发路径）。
                AudioRecord ar = audioRecord;
                if (ar == null) break;
                int readSize;
                try {
                    readSize = ar.read(shortBuffer, 0, shortBuffer.length);
                } catch (Throwable t) {
                    Log.w(TAG, "AudioRecord.read 异常，结束录音线程", t);
                    break;
                }
                // ERROR_INVALID_OPERATION(-3) / ERROR_DEAD_OBJECT(-6) 等负值：设备已不可用。
                // 不 break 的话循环会空转，主线程 join 时表现为卡死 / ANR。
                if (readSize < 0) {
                    Log.w(TAG, "AudioRecord.read 返回错误 " + readSize + "，结束录音线程");
                    break;
                }
                if (readSize > 0) {
                    // 将 short 转换为 byte 写入（小端序）
                    byte[] bData = shortsToBytes(shortBuffer, readSize);
                    try {
                        outputStream.write(bData, 0, bData.length);
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                    totalSamples += readSize;
                    if (maxDurationMs > 0
                            && totalSamples * 1000L >= (long) sampleRate * maxDurationMs) {
                        Log.i(TAG, "达到最长录音时长 " + maxDurationMs + "ms，自动结束");
                        isRecording = false;
                        final Runnable cb = onSilenceStop;
                        if (cb != null) {
                            new Handler(Looper.getMainLooper()).post(cb);
                        }
                        break;
                    }
                    if (gate != null) {
                        boolean stopNow = gate.feed(shortBuffer, readSize);
                        // 倒计时数字：约每 30ms 推一次（一帧一次左右），数字以 100ms 为单位变化（1500ms 显示 15）
                        long now = SystemClock.uptimeMillis();
                        if (now - lastStatusAt >= 30) {
                            lastStatusAt = now;
                            final StatusListener sl = statusListener;
                            if (sl != null) {
                                final boolean st = gate.isStarted();
                                final int rem = gate.getRemainMs();
                                mainHandler.post(() -> sl.onStatus(st, rem));
                            }
                        }
                        if (stopNow) {
                            Log.i(TAG, "静音超时，自动结束录音（说话 " + gate.getVoicedMs()
                                    + "ms，静音 " + gate.getSilenceMs()
                                    + "ms，门槛 " + String.format(java.util.Locale.US, "%.4f", gate.getThreshold())
                                    + "，底噪 " + String.format(java.util.Locale.US, "%.4f", gate.getNoiseFloor())
                                    + "）");
                            isRecording = false;
                            final Runnable cb = onSilenceStop;
                            if (cb != null) {
                                new Handler(Looper.getMainLooper()).post(cb);
                            }
                            break;
                        }
                    }
                }
            }
        });

        recordThread.start();
    }

    /** 最近一次录音是否包含有效语音（stopRecord 后有效） */
    public boolean lastHadSpeech() {
        return lastHadSpeech;
    }

    /**
     * 停止录音
     * @return WAV格式音频数据
     */
    public byte[] stopRecord() {
        // 用 started 而不是 isRecording 判断：静音判停会先把 isRecording 置 false，
        // 若这里直接返回空数组，自动结束时这段录音就全丢了。
        if (!started) {
            return new byte[0];
        }
        started = false;
        isRecording = false;

        // 先 stop() 让阻塞在 read() 里的线程立刻返回，再 join，且必须有超时：
        // 主线程（松手 onUp）里无限 join 会直接把输入法拖成 ANR。
        AudioRecord ar = audioRecord;
        try {
            if (ar != null && ar.getState() == AudioRecord.STATE_INITIALIZED) {
                ar.stop();
            }
        } catch (Throwable ignored) {
        }

        Thread t = recordThread;
        recordThread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        byte[] audioData;
        if (outputStream == null) {
            // startRecord 因权限/初始化失败提前 return 时 outputStream 未创建
            return new byte[0];
        }
        audioData = outputStream.toByteArray();
        // 小声说话时原始电平常常只有峰值的 1/10，先做一次限幅增益，
        // 本地 VAD 和云端模型拿到的信号都会更接近正常音量。
        audioData = applyAutoGain(audioData);
        // 整段能量分析：增益后仍没有 120ms 以上的有效语音，就认为没说话。
        // 放在增益之后，判定阈值随底噪自适应，小声说话也不受影响。
        lastHadSpeech = SilenceGate.hasSpeechPcm16(audioData);
        Log.i(TAG, "有效语音判定：" + lastHadSpeech
                + "（" + audioData.length / 32 + "ms）");

        try {
            outputStream.close();
        } catch (Exception e) {
            e.printStackTrace();
        }

        byte[] wav = pcmToWav(audioData, sampleRate, channelConfig == AudioFormat.CHANNEL_IN_MONO ? 1 : 2, 16);
        // pcmToWav 异常时绝不返回 null（调用方主线程直接读 length，null 会崩输入法）
        return wav == null ? new byte[0] : wav;
    }

    /**
     * 释放资源
     */
    public void release() {
        isRecording = false;
        started = false;
        onSilenceStop = null;
        AudioRecord ar = audioRecord;
        audioRecord = null;
        try {
            if (ar != null && ar.getState() == AudioRecord.STATE_INITIALIZED) {
                ar.stop();
            }
        } catch (Throwable ignored) {
        }
        Thread t = recordThread;
        recordThread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (ar != null) {
            try {
                ar.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 非阻塞取消：只置标志并中断 AudioRecord，不 join、不回收。
     * 供 UI 线程（隐藏键盘）调用，避免主线程等待录音线程。
     */
    public void cancelRecording() {
        isRecording = false;
        started = false;
        AudioRecord ar = audioRecord;
        if (ar != null) {
            try {
                if (ar.getState() == AudioRecord.STATE_INITIALIZED) {
                    ar.stop();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 峰值归一化：把偏小的录音拉到 -3 dBFS 附近，最多放大 4 倍（+12 dB）。
     * 只处理 PCM16LE；已经够响、或几乎无声（峰值 < 300）时原样返回，避免放大底噪。
     */
    private static byte[] applyAutoGain(byte[] pcm) {
        if (pcm == null || pcm.length < 4) return pcm;
        int peak = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            short v = (short) ((pcm[i] & 0xff) | ((pcm[i + 1] & 0xff) << 8));
            int a = v < 0 ? -v : v;
            if (a > peak) peak = a;
        }
        if (peak < 300) return pcm;
        double target = 0.7 * 32768;          // ≈ -3 dBFS
        double gain = target / peak;
        if (gain <= 1.05) return pcm;
        if (gain > 4.0) gain = 4.0;
        byte[] out = new byte[pcm.length];
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            short v = (short) ((pcm[i] & 0xff) | ((pcm[i + 1] & 0xff) << 8));
            int s = (int) Math.round(v * gain);
            if (s > 32767) s = 32767;
            if (s < -32768) s = -32768;
            out[i] = (byte) (s & 0xff);
            out[i + 1] = (byte) ((s >> 8) & 0xff);
        }
        return out;
    }

    private byte[] shortsToBytes(short[] shorts, int length) {
        byte[] bytes = new byte[length * 2];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(shorts, 0, length);
        return bytes;
    }

    public static byte[] pcmToWav(byte[] pcmData, int sampleRate, int channels, int bitsPerSample) {
        int dataSize = pcmData.length;
        int totalSize = dataSize + 36;
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        try {
            out.write("RIFF".getBytes());
            writeInt(out, totalSize);
            out.write("WAVE".getBytes());
            out.write("fmt ".getBytes());
            writeInt(out, 16);
            writeShort(out, (short) 1);
            writeShort(out, (short) channels);
            writeInt(out, sampleRate);

            int byteRate = sampleRate * channels * bitsPerSample / 8;
            writeInt(out, byteRate);

            short blockAlign = (short) (channels * bitsPerSample / 8);
            writeShort(out, blockAlign);
            writeShort(out, (short) bitsPerSample);

            out.write("data".getBytes());
            writeInt(out, dataSize);
            out.write(pcmData);

            return out.toByteArray();
        } catch (Exception e) {
            e.printStackTrace();
        }
        // 保持"永不返回 null"的契约：失败时给空数组，避免调用方空指针崩溃
        return new byte[0];
    }

    private static void writeInt(ByteArrayOutputStream out, int value) throws IOException {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
        out.write((value >> 16) & 0xff);
        out.write((value >> 24) & 0xff);
    }

    private static void writeShort(ByteArrayOutputStream out, short value) throws IOException {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
    }
}
