package com.osfans.trime.util;

import android.Manifest;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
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

    private AudioRecord audioRecord;
    private boolean isRecording;
    /** 是否真正开始过录音（区分"从未开始"和"录音线程已自行结束"） */
    private volatile boolean started;

    private final int sampleRate = 16000;
    private final int channelConfig = AudioFormat.CHANNEL_IN_MONO;
    private final int audioFormat = AudioFormat.ENCODING_PCM_16BIT;

    private int bufferSize;
    private ByteArrayOutputStream outputStream;
    private Thread recordThread;

    /** 说完话静音多久自动结束（毫秒）；<=0 关闭 */
    private final int silenceTimeoutMs;
    /** 静音自动结束时回调（回到主线程） */
    private volatile Runnable onSilenceStop;

    public AudioRecorderHelper() {
        this(0);
    }

    public AudioRecorderHelper(int silenceTimeoutMs) {
        this.silenceTimeoutMs = silenceTimeoutMs;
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
            SilenceGate gate = silenceTimeoutMs > 0 ? new SilenceGate(silenceTimeoutMs, true) : null;

            while (isRecording) {
                int readSize = audioRecord.read(shortBuffer, 0, shortBuffer.length);
                if (readSize > 0) {
                    // 将 short 转换为 byte 写入（小端序）
                    byte[] bData = shortsToBytes(shortBuffer, readSize);
                    try {
                        outputStream.write(bData, 0, bData.length);
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                    if (gate != null && gate.feed(shortBuffer, readSize)) {
                        Log.i(TAG, "静音超时，自动结束录音");
                        isRecording = false;
                        final Runnable cb = onSilenceStop;
                        if (cb != null) {
                            new Handler(Looper.getMainLooper()).post(cb);
                        }
                        break;
                    }
                }
            }
        });

        recordThread.start();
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

        try {
            if (recordThread != null) {
                recordThread.join();
            }
        } catch (InterruptedException e) {
            e.printStackTrace();
        }

        try {
            if (audioRecord != null && audioRecord.getState() == AudioRecord.STATE_INITIALIZED) {
                audioRecord.stop();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        byte[] audioData;
        if (outputStream == null) {
            // startRecord 因权限/初始化失败提前 return 时 outputStream 未创建
            return new byte[0];
        }
        audioData = outputStream.toByteArray();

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
        if (audioRecord != null) {
            try {
                audioRecord.release();
            } catch (Exception e) {
                e.printStackTrace();
            }
            audioRecord = null;
        }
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
