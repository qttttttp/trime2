/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * LocalModelManager.java — trime2 本地 ASR 模型管理器（sherpa-onnx）
 *
 * 职责：
 *   1) 维护模型清单（SenseVoice / TeleSpeech-CTC / FireRed-CTC / X-ASR-流式）
 *   2) 模型来源"本地优先"：先查用户手动放好的本地目录，没有才从 GitHub Releases 下载
 *      - 本地目录：/sdcard/Download/sherpa_models/<id>/（文件夹或 spec.zip 同名 ZIP）
 *                 或 <外部文件目录>/sherpa_models/<id>/
 *      - ensure()：已就绪 → 本地导入 → 在线下载（断点续传，解压后"平铺"到私有目录）
 *   3) 完整性校验（文件存在 + 最小体积），就绪检查，删除，占用统计
 *   4) 模型不进 APK：全部放在 context.getFilesDir()/sherpa_models/<id>/
 *
 * 设计要点（参考 BiBi Keyboard 的 AsrLocalModelSpecs + ModelDownloadService）：
 *   - APK 只带 sherpa-onnx 运行时（约 7MB/ABI），模型按需下载，避免包体爆炸。
 *   - 下载用应用已有的 OkHttp 4.9.1；解压用 java.util.zip 原生 API，不新增依赖。
 *   - 所有耗时操作在后台线程，回调统一回主线程。
 */
package com.osfans.trime.speech;

import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;

import com.osfans.trime.BuildConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public final class LocalModelManager {
    private static final String TAG = "LocalAsr";

    /** 模型 ZIP 下载地址前缀：改成你自己 GitHub Releases 的 models tag */
    public static final String MODEL_BASE_URL =
            "https://github.com/BryceWG/BiBi-Keyboard/releases/download/models/";

    public static final class ModelSpec {
        public final String id;          // 引擎 id，写进 recognition_service = "local:" + id
        public final String label;       // 列表显示名
        public final String zip;         // releases 上的 ZIP 文件名
        public final long minBytes;      // 解压后 model.onnx 的最小合理体积，用于完整性校验
        public final boolean streaming;  // 是否流式（Transducer）

        ModelSpec(String id, String label, String zip, long minBytes, boolean streaming) {
            this.id = id; this.label = label; this.zip = zip;
            this.minBytes = minBytes; this.streaming = streaming;
        }
    }

    /**
     * 清单：只保留 SenseVoice int8（实测可用、中英日韩粤、体积/速度平衡）。
     * 其余模型（TeleSpeech / FireRed / X-ASR 流式）实测下载后无法正常就绪或识别，
     * 已从列表移除，避免用户点了却下载失败/识别报错。加载分支保留在 LocalAsrEngine，
     * 日后若模型可用，在这里加回对应 ModelSpec 即可。
     */
    private static final List<ModelSpec> SPECS = Collections.unmodifiableList(Arrays.asList(
            new ModelSpec("sensevoice", "SenseVoice int8（中英日韩粤）",
                    "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.zip", 40L << 20, false)
    ));

    public interface Callback {
        void onSuccess(String message);
        void onFailure(String message);
        void onProgress(int percent);
    }

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(true).followSslRedirects(true).build();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 取消下载时统一用这个消息，UI 据此区分“用户取消”和“真失败” */
    public static final String CANCELLED = "已取消";

    /** 当前下载的取消标志与活动连接：取消时立即中断 socket 读取，不必等下一块数据 */
    private static final java.util.concurrent.atomic.AtomicBoolean sCancelled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile okhttp3.Call sActiveCall;
    private static volatile String sActiveId;

    /** 取消指定模型的下载（id 为空表示取消当前任务） */
    public static void cancel(String id) {
        if (id != null && sActiveId != null && !id.equals(sActiveId)) return;
        sCancelled.set(true);
        okhttp3.Call c = sActiveCall;
        if (c != null) {
            try { c.cancel(); } catch (Throwable ignored) { }
        }
    }

    public static boolean isDownloading(String id) {
        return sActiveId != null && (id == null || id.equals(sActiveId));
    }

    private LocalModelManager() {}

    public static List<ModelSpec> specs() { return SPECS; }

    public static ModelSpec find(String id) {
        for (ModelSpec s : SPECS) if (s.id.equals(id)) return s;
        return null;
    }

    /**
     * 本地优先：按清单顺序返回第一个已下载就绪的模型 id；一个都没有则返回 null。
     * 清单首项是 SenseVoice（准确率最高），所以"本地优先"默认挑它。
     */
    public static String firstReadyId(Context c) {
        // ① 私有目录已就绪的
        for (ModelSpec s : SPECS) if (isReady(c, s.id)) return s.id;
        // ② 外部目录手动放好的（尚未导入，但初始化时会 ensure 导入）
        for (ModelSpec s : SPECS) if (findLocalSource(c, s.id) != null) return s.id;
        return null;
    }

    /** 模型根目录：filesDir/sherpa_models/<id>/model.onnx + tokens.txt */
    public static File modelDir(Context c, String id) {
        return new File(c.getFilesDir(), "sherpa_models" + File.separator + id);
    }

    public static File modelFile(Context c, String id) {
        return new File(modelDir(c, id), "model.onnx");
    }

    public static File tokensFile(Context c, String id) {
        return new File(modelDir(c, id), "tokens.txt");
    }

    /** 流式 Transducer 的三件套（若存在） */
    public static File encoderFile(Context c, String id) {
        return new File(modelDir(c, id), "encoder.onnx");
    }
    public static File decoderFile(Context c, String id) {
        return new File(modelDir(c, id), "decoder.onnx");
    }
    public static File joinerFile(Context c, String id) {
        return new File(modelDir(c, id), "joiner.onnx");
    }

    /** 就绪 = model.onnx 存在且大于阈值；流式还要三件套；tokens.txt 必须有 */
    public static boolean isReady(Context c, String id) {
        ModelSpec spec = find(id);
        if (spec == null) return false;
        File dir = modelDir(c, id);
        if (!dir.isDirectory()) return false;
        File tokens = tokensFile(c, id);
        if (!tokens.isFile() || tokens.length() < 16) return false;
        if (spec.streaming) {
            return readyFile(encoderFile(c, id), spec.minBytes)
                    && decoderFile(c, id).isFile()
                    && joinerFile(c, id).isFile();
        }
        return readyFile(modelFile(c, id), spec.minBytes);
    }

    private static boolean readyFile(File f, long minBytes) {
        return f.isFile() && f.length() >= minBytes;
    }

    public static String readySummary(Context c) {
        StringBuilder sb = new StringBuilder();
        for (ModelSpec s : SPECS) sb.append(s.id).append(isReady(c, s.id) ? "✓ " : "✗ ");
        return sb.toString().trim();
    }

    /** 删除模型，释放空间 */
    public static boolean delete(Context c, String id) {
        File dir = modelDir(c, id);
        return deleteRecursive(dir);
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) if (!deleteRecursive(k)) return false;
        }
        return f.delete();
    }

    //=====================================================================
    // r27.3：本地优先——先查用户手动放好的模型文件，没有才在线下载。
    // 用户可把模型放在下列任一目录（ZIP 或已解压的文件夹均可）：
    //   /sdcard/Download/sherpa_models/<id>/       （推荐，外部公共目录）
    //   <filesDir>/sherpa_models/<id>/              （应用私有，导入目标）
    // 也支持 spec.zip 同名 ZIP 直接放在 sherpa_models/ 根目录。
    //=====================================================================

    /** 外部候选目录：公共 Download/sherpa_models + 应用外部文件目录 */
    private static File[] localSourceDirs(Context c) {
        List<File> dirs = new ArrayList<>();
        try {
            File pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (pub != null) dirs.add(new File(pub, "sherpa_models"));
        } catch (Throwable ignored) { }
        try {
            File ext = c.getExternalFilesDir("sherpa_models");
            if (ext != null) dirs.add(ext);
        } catch (Throwable ignored) { }
        return dirs.toArray(new File[0]);
    }

    /**
     * 在本机候选目录里找已手动放好的模型源。
     * 返回：① <dir>/<id>/ 文件夹（已解压，含 onnx+tokens）；② <dir>/<spec.zip> ZIP；找不到 null。
     */
    public static File findLocalSource(Context c, String id) {
        ModelSpec spec = find(id);
        if (spec == null) return null;
        for (File dir : localSourceDirs(c)) {
            if (!dir.isDirectory()) continue;
            File folder = new File(dir, id);
            if (folder.isDirectory() && looksLikeModel(folder, spec)) return folder;
            File zip = new File(dir, spec.zip);
            if (zip.isFile() && zip.length() > 1024) return zip;
        }
        return null;
    }

    /** 目录里是否含推理所需文件（onnx + tokens） */
    private static boolean looksLikeModel(File dir, ModelSpec spec) {
        File tokens = new File(dir, "tokens.txt");
        if (!tokens.isFile() || tokens.length() < 16) return false;
        if (spec.streaming) {
            return new File(dir, "encoder.onnx").isFile()
                    && new File(dir, "decoder.onnx").isFile()
                    && new File(dir, "joiner.onnx").isFile();
        }
        return new File(dir, "model.onnx").isFile() && new File(dir, "model.onnx").length() >= spec.minBytes;
    }

    /**
     * 确保模型就绪：① 私有目录已就绪→直接成功；② 本机有手动放好的模型→导入；
     * ③ 都没有→在线下载。全部后台线程，回调主线程。
     * 这是"本地优先"的核心入口，引擎初始化 / 用户下载时都走它。
     */
    public static void ensure(final Context c, final String id, final Callback cb) {
        final ModelSpec spec = find(id);
        if (spec == null) { fireFailure(cb, "未知模型: " + id); return; }
        new Thread(() -> {
            sCancelled.set(false);
            sActiveId = id;
            try {
                // ① 已就绪
                if (isReady(c, id)) {
                    fireSuccess(cb, "模型已就绪: " + spec.label);
                    return;
                }
                // ② 本机手动放好的：导入（文件夹直接复制，ZIP 解压）
                File src = findLocalSource(c, id);
                if (src != null) {
                    fireProgress(cb, 30);
                    File dst = modelDir(c, id);
                    if (src.isDirectory()) {
                        copyModelFiles(src, dst);
                    } else {
                        unzipFlat(src, dst, cb);
                    }
                    fireProgress(cb, 92);
                    if (isReady(c, id)) {
                        fireSuccess(cb, "已从本地目录导入: " + spec.label);
                        return;
                    }
                    // 导入后仍不完整 → 清理残留，继续走在线下载（不单独报错，避免重复提示）
                    deleteRecursive(dst);
                }
                // ③ 本地没有 / 不完整 → 在线下载
                downloadSync(c, id, spec, cb);
            } catch (Exception e) {
                android.util.Log.w(TAG, "ensure " + id + " failed", e);
                fireFailure(cb, sCancelled.get() ? CANCELLED : "本地导入失败: " + e.getMessage());
            } finally {
                if (id.equals(sActiveId)) sActiveId = null;
                sActiveCall = null;
            }
        }, "asr-model-ensure-" + id).start();
    }

    /** 把已解压模型目录里的推理文件平铺复制到目标目录 */
    private static void copyModelFiles(File src, File dst) throws IOException {
        if (!dst.isDirectory() && !dst.mkdirs()) throw new IOException("无法创建目录: " + dst);
        File[] kids = src.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (!f.isFile()) continue;
            String out = flatName(f.getName().toLowerCase(Locale.ROOT));
            if (out == null) continue;
            try (InputStream in = new java.io.FileInputStream(f);
                 FileOutputStream fos = new FileOutputStream(new File(dst, out))) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
            }
        }
    }

    /** 在线下载 + 解压 + 校验（供 ensure 在当前线程直接调用，不另起线程） */
    private static void downloadSync(Context c, String id, ModelSpec spec, Callback cb) throws IOException {
        File cache = new File(c.getCacheDir(), spec.zip);
        downloadFile(spec.zip, cache, cb);
        fireProgress(cb, 92);
        unzipFlat(cache, modelDir(c, id), cb);
        if (!isReady(c, id)) throw new IOException("解压后文件不完整，请重新下载");
        fireSuccess(cb, "模型已安装: " + spec.label);
    }

    /** 下载 + 解压（后台线程），回调主线程。保留原入口；用户主动"下载"仍走在线。 */
    public static void download(final Context c, final String id, final Callback cb) {
        final ModelSpec spec = find(id);
        if (spec == null) { fireFailure(cb, "未知模型: " + id); return; }
        new Thread(() -> {
            sCancelled.set(false);
            sActiveId = id;
            File cache = new File(c.getCacheDir(), spec.zip);
            try {
                downloadFile(spec.zip, cache, cb);
                fireProgress(cb, 92);
                unzipFlat(cache, modelDir(c, id), cb);
                // 校验
                if (!isReady(c, id)) {
                    fireFailure(cb, "解压后文件不完整，请重新下载");
                    return;
                }
                fireSuccess(cb, "模型已安装: " + spec.label);
            } catch (Exception e) {
                android.util.Log.w(TAG, "download " + id + " failed", e);
                fireFailure(cb, sCancelled.get() ? CANCELLED : "下载失败: " + e.getMessage());
            } finally {
                // 不删 cache：保留已下载部分，取消/失败后重试可断点续传
                if (id.equals(sActiveId)) sActiveId = null;
                sActiveCall = null;
            }
        }, "asr-model-download-" + id).start();
    }

    private static void downloadFile(String name, File dest, Callback cb) throws IOException {
        long existing = dest.isFile() ? dest.length() : 0L;
        Request.Builder rb = new Request.Builder().url(MODEL_BASE_URL + name);
        if (existing > 0) rb.header("Range", "bytes=" + existing + "-");
        okhttp3.Call call = HTTP.newCall(rb.build());
        sActiveCall = call;
        try (Response resp = call.execute()) {
            if (!resp.isSuccessful() && resp.code() != 206) {
                if (resp.code() == 416) return; // 已完整下载
                throw new IOException("HTTP " + resp.code());
            }
            boolean append = resp.code() == 206 && existing > 0;
            ResponseBody body = resp.body();
            if (body == null) throw new IOException("空响应");
            long total = body.contentLength() + (append ? existing : 0);
            try (InputStream in = body.byteStream();
                 FileOutputStream out = new FileOutputStream(dest, append)) {
                byte[] buf = new byte[64 * 1024];
                long done = append ? existing : 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (sCancelled.get()) throw new IOException(CANCELLED);
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0) fireProgress(cb, (int) Math.min(90, done * 90 / total));
                }
                out.flush();
            }
        } finally {
            if (sActiveCall == call) sActiveCall = null;
        }
    }

    /**
     * 把 ZIP 内的 model.onnx/tokens.txt/encoder/decoder/joiner "平铺"到目标目录，
     * 屏蔽官方包里的目录层级差异（不同版本目录名不一样）。
     */
    private static void unzipFlat(File zipFile, File target, Callback cb) throws IOException {
        if (!target.isDirectory() && !target.mkdirs()) throw new IOException("无法创建目录: " + target);
        try (ZipInputStream zis = new ZipInputStream(new java.io.FileInputStream(zipFile))) {
            ZipEntry e;
            byte[] buf = new byte[64 * 1024];
            while ((e = zis.getNextEntry()) != null) {
                if (sCancelled.get()) throw new IOException(CANCELLED);
                if (e.isDirectory()) continue;
                String lower = e.getName().toLowerCase(Locale.ROOT);
                String out = flatName(lower);
                if (out == null) continue;
                File dst = new File(target, out);
                try (FileOutputStream fos = new FileOutputStream(dst)) {
                    int n;
                    while ((n = zis.read(buf)) != -1) fos.write(buf, 0, n);
                }
            }
        }
    }

    /** 只保留推理需要的文件，统一重命名 */
    private static String flatName(String entry) {
        String base = entry.substring(entry.lastIndexOf('/') + 1);
        if (base.equals("tokens.txt")) return "tokens.txt";
        if (base.equals("model.int8.onnx") || base.equals("model.onnx") || base.equals("model.fp32.onnx"))
            return "model.onnx";
        if (base.contains("encoder") && base.endsWith(".onnx")) return "encoder.onnx";
        if (base.contains("decoder") && base.endsWith(".onnx")) return "decoder.onnx";
        if (base.contains("joiner") && base.endsWith(".onnx")) return "joiner.onnx";
        return null;
    }

    private static void fireProgress(Callback cb, int p) {
        if (cb == null) return;
        MAIN.post(() -> { try { cb.onProgress(p); } catch (Throwable ignored) {} });
    }
    private static void fireSuccess(Callback cb, String m) {
        if (cb == null) return;
        MAIN.post(() -> { try { cb.onSuccess(m); } catch (Throwable ignored) {} });
    }
    private static void fireFailure(Callback cb, String m) {
        if (cb == null) return;
        MAIN.post(() -> { try { cb.onFailure(m); } catch (Throwable ignored) {} });
    }
}
