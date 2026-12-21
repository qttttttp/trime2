/*
 * Copyright (C) 2015-present, osfans
 * waxaca@163.com https://github.com/osfans
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.osfans.trime;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Vibrator;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.TextUtils;
import android.util.Log;
import android.view.accessibility.AccessibilityManager;
import android.widget.Toast;


import com.androlua.LuaUtil;
import com.osfans.trime.data.opencc.OpenCCDictManager;
import com.osfans.trime.speech.LocalAsrEngine;
import com.osfans.trime.speech.LocalModelManager;
import com.osfans.trime.speech.RecognizerListener;
import com.osfans.trime.speech.VivoRecognizer;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.AudioRecorderHelper;
import com.osfans.trime.util.Function;
import com.osfans.trime.core.Rime;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import static android.Manifest.permission.RECORD_AUDIO;
import static android.content.Context.VIBRATOR_SERVICE;

/**
 * {@link RecognitionListener 語音輸入}
 */
class Speech implements RecognitionListener, RecognizerListener {
    public static final String RES_ID = "RES_ID";
    public static final String NAME = "NAME";
    public static final String config = "config";

    private AiClient mAsrClient;
    private AudioRecorderHelper mAudioRecorderHelper;
    private String mLocalModelId = null;   // local:<id> 本地引擎；null 表示非本地引擎
    private VivoRecognizer vSpeech;
    private final Vibrator mVibrator;
    private int duration = 10;
    private SpeechRecognizer speech = null;
    private boolean mDefaultRecognizer = false;
    private String mCfg = null;   // 创建当前引擎时用的配置,用于检测"切换引擎"
    private String mAsrSig = null; // 创建引擎时的 asr_config 签名,用于检测配置变更

    private Intent recognizerIntent;
    private String TAG = "Speech";
    private TrimeService context;
    private int state = STATE_CANCEL;
    public static final int STATE_DONE = -1;
    public static final int STATE_ERROR = -2;
    public static final int STATE_READY = 0;
    public static final int STATE_BEGIN = 1;
    public static final int STATE_END = 2;
    public static final int STATE_START = 3;
    public static final int STATE_CANCEL = -3;

    /**
     * 识别会话号。点击式允许在上一轮还在识别时直接开始新一轮，
     * 旧回调回来时用会话号丢弃，避免上一次的结果盖住这一轮。
     */
    private volatile int mSession;

    public Speech(TrimeService context) {
        this.context = context;
        mVibrator = (Vibrator) context.getSystemService(VIBRATOR_SERVICE);
        SharedPreferences pref = Function.getPref(context);
        duration = (int) (pref.getInt("key_vibrate_duration", duration) * 1.5);

        // r27.224：所有提示音（开始/结束/成功/失败/取消）全部移除。
        // 录音过程由 VoiceIndicatorView 的浮动动画提示，错误/失败/取消也在同一颗胶囊里出文字。

        initEngine();
    }

    /**
     * 按当前 recognition_service 配置创建识别引擎。
     * 配置取值:
     *   "ai1"             第一套 AI 引擎,读主题 asr_config(录音后自己发请求)
     *   "ai2"             第二套 AI 引擎,读主题 asr_config2(录音后自己发请求)
     *   "local:<id>"      本地引擎(sherpa-onnx),id 见 LocalModelManager
     *   "vivo"            vivo 语音 SDK
     *   "默认"             系统默认识别服务 SpeechRecognizer
     *   "显示名/包名/类名"  系统里某个具体的 RecognitionService(小爱、讯飞、Google 等)
     */
    /**
     * 解析"生效"的识别引擎配置：完全由用户在列表里显式选择的 recognition_service 决定。
     * 取消"本地优先"自动覆盖——想用本地引擎就在列表里选一个 本地·xxx，否则严格用所选引擎。
     * 本地模型是否就绪仍由 initEngine/start 各自校验，不影响这里的选择。
     */
    private String resolveEngineCfg() {
        return Function.getPref(context).getString("recognition_service", "vivo");
    }

    private void initEngine() {
        releaseEngine();
        String cfg = resolveEngineCfg();
        mCfg = cfg;
        mAsrSig = ThemeManager.getAsrConfigSignature();
        // 按引擎值选对应 client:ai1→asr_config,ai2→asr_config2(没配置则为 null)
        mAsrClient = ThemeManager.getAsrClientForEngine(cfg);

        // 用 lastIndexOf 解析:显示名里带 "/" 也不会错位(旧代码 split("/") 取 [1][2] 会崩)
        int p2 = cfg.lastIndexOf('/');
        int p1 = p2 > 0 ? cfg.lastIndexOf('/', p2 - 1) : -1;
        if (p1 >= 0) {
            String pkg = cfg.substring(p1 + 1, p2);
            String cls = cfg.substring(p2 + 1);
            Log.i(TAG, "Speech: " + pkg + ":" + cls);
            speech = createRecognizer(new ComponentName(pkg, cls));
            if (speech == null) {
                // 该服务被卸载/禁用/不导出 → 回退系统默认,不让语音功能整个失效
                Log.w(TAG, "指定识别服务不可用,回退系统默认: " + pkg + "/" + cls);
                speech = createRecognizer(null);
            }
        } else if (cfg.startsWith("local:")) {
            // 本地引擎:复用 AI 录音路径(录 WAV),但不发网络请求,交给 LocalAsrEngine。
            String id = cfg.substring("local:".length());
            if (LocalAsrEngine.available() && LocalModelManager.find(id) != null) {
                mLocalModelId = id;
                mAudioRecorderHelper = createRecorder();
                // 本地优先：初始化时即确保模型就绪——先查本地目录导入，没有才在线下载。
                // 已就绪时 ensure 立即回调、不做任何 IO，可安全重复调用。
                LocalModelManager.ensure(context, id, new LocalModelManager.Callback() {
                    @Override public void onSuccess(String m) { Log.i(TAG, "本地模型: " + m); }
                    @Override public void onFailure(String m) { Log.w(TAG, "本地模型: " + m); }
                    @Override public void onProgress(int p) { }
                });
            } else {
                // AAR 缺失或 id 不认识:不设任何引擎,让 start() 报"无可用引擎",避免误走云端
                Log.w(TAG, "本地引擎不可用(AAR缺失或未知id): " + id);
            }
        } else if (mAsrClient != null) {
            // ai1/ai2 都走 AI 录音识别路径,只是用的 client(配置)不同。
            mAudioRecorderHelper = createRecorder();
        } else if (cfg.equals("vivo")) {
            vSpeech = new VivoRecognizer(context, this);
        } else {
            // "默认"(以及 ai 未配置、旧版残留值) → 系统默认识别服务。
            // 旧实现里 "默认" 会掉进 vivo 分支,非 vivo 机型上必然失败。
            speech = createRecognizer(null);
        }
    }

    /**
     * 供 TrimeService.applySpeechEngineChange() 调用:用户在设置页切换语音引擎后立即重建。
     * 与 start() 里的比对兜底互补——这里做到"选择即生效",不必等下次按语音键。
     */
    void reloadEngine() {
        initEngine();
        state = STATE_CANCEL;
    }

    /**
     * 创建录音器，并接线"静音自动结束"：
     * 说完后静音 voice_silence_timeout_ms（默认 1500ms，0=关闭）就自动调用 stop()，
     * 用户不必一直按住语音键。
     */
    private AudioRecorderHelper createRecorder() {
        // 第二个参数是单次录音上限：点击式抬手后麦克风会一直开着，
        // 静音判停被关闭或说话一直没有停顿时，靠它兜底，避免无限录音。
        AudioRecorderHelper helper = new AudioRecorderHelper(silenceTimeoutMs(), 60000);
        helper.setOnSilenceStop(() -> {
            if (state == STATE_BEGIN) {
                Log.i(TAG, "静音自动结束录音");
                stop();
            }
        });
        return helper;
    }

    /** 静音判停时长（毫秒），0 表示不判停 */
    private int silenceTimeoutMs() {
        try {
            int v = Function.getPref(context).getInt("voice_silence_timeout_ms", 1500);
            return v >= 0 && v <= 10000 ? v : 1500;
        } catch (Throwable t) {
            return 1500;
        }
    }

    private void releaseEngine() {
        mLocalModelId = null;
        if (mAudioRecorderHelper != null) {
            try { mAudioRecorderHelper.release(); } catch (Exception ignored) { }
            mAudioRecorderHelper = null;
        }
        if (vSpeech != null) {
            try { vSpeech.cancel(); } catch (Exception ignored) { }
            try { vSpeech.destroy(); } catch (Exception ignored) { }
            vSpeech = null;
        }
        if (speech != null) {
            try { speech.cancel(); } catch (Exception ignored) { }
            try { speech.destroy(); } catch (Exception ignored) { }
            speech = null;
        }
    }

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return context.checkSelfPermission(RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void openPermissionSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "openPermissionSettings failed", e);
        }
    }


    private SpeechRecognizer createRecognizer(ComponentName cn) {
        try {
            SpeechRecognizer r = (cn == null)
                    ? SpeechRecognizer.createSpeechRecognizer(context)
                    : SpeechRecognizer.createSpeechRecognizer(context, cn);
            if (r != null) {
                r.setRecognitionListener(this);
                mDefaultRecognizer = (cn == null);
            }
            return r;
        } catch (Exception e) {
            Log.w(TAG, "createRecognizer failed: " + (cn == null ? "default" : cn.flattenToShortString()), e);
            return null;
        }
    }

    private HashMap<String, ComponentName> getService(Context context) {
        HashMap<String, ComponentName> appMap = new HashMap<>();
        ArrayList<String> list = new ArrayList<String>();
        PackageManager manager = context.getPackageManager();
        Intent mainIntent = new Intent(RecognitionService.SERVICE_INTERFACE); //取出Intent 为Action_Main的程序
        List<ResolveInfo> apps = manager.queryIntentServices(mainIntent, 0); //利用包管理器将起取出来
        Collections.sort(apps, new ResolveInfo.DisplayNameComparator(manager));

        int count = apps.size();
        for (int i = 0; i < count; i++) {
            //ApplicationInfo application = new ApplicationInfo();
            ResolveInfo info = apps.get(i);

            CharSequence title = info.loadLabel(manager);
            ComponentName componentName = new ComponentName(
                    info.serviceInfo.applicationInfo.packageName,
                    info.serviceInfo.name);
            appMap.put(title.toString(), componentName);
        }
        return appMap;
    }

    /** 触觉反馈：提示音已全部去掉，只留振动（用户关了振动则什么也不做） */
    private void feedback() {
        vibrate();
    }

    public void vibrate() {
        if (mVibrator != null) {
            mVibrator.cancel();
            mVibrator.vibrate(duration);
        }
    }

    /**
     * 在录音浮动提示里出文字；没有浮动窗口时（键盘已收）才退回 Toast。
     * 识别失败回调可能来自 OkHttp / 本地识别线程，碰 View 必须切主线程。
     */
    private void showNotice(String text, boolean error) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            doShowNotice(text, error);
        } else {
            mMainHandler.post(() -> doShowNotice(text, error));
        }
    }

    private void doShowNotice(String text, boolean error) {
        TrimeService svc = TrimeService.getInstance();
        if (svc == null || !svc.showVoiceMessage(text, error)) {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
        }
    }

    private void alert(String text) {
        showNotice(text, true);
    }

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /**
     * 统一的"识别结果 → 上屏"流程。
     * <p>
     * OpenCC 转换首次调用要加载词典(实测可达数秒),原来它和 Lua 回调、commitText
     * 全在主线程跑,而这几步正好处在 SpeechRecognizer 的主线程 Handler 回调里 ——
     * 于是出现 "duration=5008ms ... InternalRecognitionListener.handleMessage",
     * 键盘整块卡住。这里把转换挪到后台线程,只把 Lua 回调和上屏 post 回主线程。
     */
    private void deliverResult(final String raw, final boolean s2t2, final boolean s2t) {
        if (raw == null) return;
        new Thread(() -> {
            String text = raw;
            if (s2t2) {
                try {
                    text = OpenCCDictManager.convertLine(raw, s2t ? "s2t.json" : "t2s.json");
                } catch (Throwable e) {
                    Log.w(TAG, "OpenCC convert failed", e);
                }
            }
            final String out = text;
            mMainHandler.post(() -> commitResult(out));
        }, "speech-convert").start();
    }

    /** 必须在主线程:ThemeManager.callFunction 跑 Lua,commitText 操作输入连接 */
    private void commitResult(String result) {
        try {
            TrimeService trime = TrimeService.getInstance();
            if (trime == null || result == null) return;
            Object ret = ThemeManager.callFunction("onSpeechResults", result);
            if (ret != null) {
                if (ret.equals(Boolean.FALSE)) return;
                if (ret instanceof String) result = ret.toString();
            }
            trime.commitText(result);
        } catch (Throwable e) {
            Log.w(TAG, "commitResult failed", e);
        }
    }


    public void start() {
        // 兜底:每次开始识别前比对配置,变了就地把引擎换掉。
        // 常规切换由 VoiceInputDialog → TrimeService.applySpeechEngineChange() 即时处理,
        // 这里是双保险(asr_config 被主题脚本热改、或偏好在别处被改时也能生效)。
        // 用解析后的"生效配置"比对：本地模型下载完成后，下次按语音键会自动切到本地引擎，
        // 用户关掉"本地优先"开关或显式选了别的引擎也会即时生效。
        String cfgNow = resolveEngineCfg();
        String asrSig = ThemeManager.getAsrConfigSignature();
        boolean engineChanged = mCfg == null || !mCfg.equals(cfgNow);
        boolean asrChanged = mAsrSig == null || !mAsrSig.equals(asrSig);
        if (engineChanged || asrChanged) {
            if (asrChanged) {
                Log.i(TAG, "asr_config 已变更,重建 ASR 客户端");
                ThemeManager.reloadAsrClient();
            }
            if (engineChanged) {
                Log.i(TAG, "识别引擎已切换: " + mCfg + " -> " + cfgNow);
            }
            initEngine();
            state = STATE_CANCEL;   // 换了引擎,旧状态作废
        }

        if (!hasAudioPermission()) {
            alert("缺少录音权限，请在系统设置中授予");
            feedback();
            return;
        }
        if (speech == null && vSpeech == null && mAudioRecorderHelper == null) {
            alert("无可用的识别引擎，请在语音设置中选择");
            feedback();
            return;
        }
        if (speech != null && mDefaultRecognizer && !SpeechRecognizer.isRecognitionAvailable(context)) {
            alert("系统无默认识别服务，请选择其他引擎");
            feedback();
            return;
        }
        Log.i(TAG, "start " + state);
        switch (state) {
            case STATE_BEGIN:
                stop();
                break;
            case STATE_START:
            case STATE_READY:
                cancel();
                break;
            case STATE_END:
                // 上一轮已松手、正在识别/上屏：点击式下再点一次是“重新开始”，
                // 不是只取消。会话号自增后，旧结果回来会被丢弃。
                cancel();
                startListening();
                break;
            default:
                startListening();
        }
    }

    private void startListening() {
        mSession++;
        if (mLocalModelId != null && !LocalModelManager.isReady(context, mLocalModelId)) {
            // 本地优先：未就绪时自动触发"本地导入优先→在线下载"，而不是让用户手动去找。
            // 首次可能正在准备中，提示稍后重试；模型就绪后下次按键直接可用。
            com.osfans.trime.speech.LocalModelManager.ModelSpec sp = LocalModelManager.find(mLocalModelId);
            String label = sp == null ? mLocalModelId : sp.label;
            final String mid = mLocalModelId;
            LocalModelManager.ensure(context, mid, new LocalModelManager.Callback() {
                @Override public void onSuccess(String m) { Log.i(TAG, "本地模型: " + m); }
                @Override public void onFailure(String m) { Log.w(TAG, "本地模型: " + m); }
                @Override public void onProgress(int p) { }
            });
            alert("本地模型「" + label + "」准备中，请稍候");
            feedback();
            state = STATE_CANCEL;
            return;
        }
        if (mAudioRecorderHelper != null) {
            // 静音时长每次重新读：设置里改过之后不必重启输入法，更不能再吃构造时的旧值。
            mAudioRecorderHelper.setSilenceTimeoutMs(silenceTimeoutMs());
            // r27.223：VAD 的"是否开口 + 剩余静音毫秒"转给浮动提示，
            // 在声波动画旁边直接画倒计时数字，不再弹那条 Toast。
            mAudioRecorderHelper.setOnStatus((started, remainMs) -> {
                TrimeService s = TrimeService.getInstance();
                if (s != null) s.updateVoiceStatus(started, remainMs);
            });
            mAudioRecorderHelper.startRecord();
            // 不再播"开始"提示音：改为键盘上方浮出的声波提示。
            TrimeService svc = TrimeService.getInstance();
            if (svc != null) svc.showVoiceIndicator();
            state = STATE_START;
            state = STATE_BEGIN;
        } else if (vSpeech != null) {
            vSpeech.startInputting();
            state = STATE_START;
        } else if (speech != null) {
            recognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            // EXTRA_LANGUAGE_MODEL 是 RecognizerIntent 的必填项,缺了会被识别服务
            // 直接拒绝(ERROR_CLIENT / IllegalArgumentException),这正是"默认引擎用不了"的原因之一
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.getPackageName());
            // 尽量走在线识别:部分机型离线引擎只给 10 秒,在线一般更宽松也更准
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false);
            // 这三个只影响"说完后多久判定结束",很多机型会忽略,加上没有副作用
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L);
            //recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en");
            //recognizerIntent.putExtra(RecognizerIntent.EXTRA_PROMPT, "開始語音");
            speech.startListening(recognizerIntent);
            state = STATE_START;
        }

    }

    public void cancel() {
        feedback();   // 只有振动，不再有取消提示音
        state = STATE_CANCEL;
        mSession++;   // 取消后，旧识别结果不再上屏
        TrimeService svc = TrimeService.getInstance();
        if (svc != null) {
            svc.hideVoiceIndicator();
            // 取消也在浮动窗口里说一声（中性灰标，不当作错误）
            svc.showVoiceMessage("已取消", false);
        }
        if (vSpeech != null)
            vSpeech.cancel();
        if (speech != null)
            speech.cancel();
    }

    public void stop() {
        // 松手(onUp)在主线程调用：这里任何异常都不能穿透到输入事件分发，
        // 否则整个输入法进程被打断，表现为"松开语音键就闪退"。
        try {
            Log.i(TAG, "stop");
            // 录音结束，先收掉浮动提示（不再播"结束"提示音）
            TrimeService svc = TrimeService.getInstance();
            if (svc != null) svc.hideVoiceIndicator();
            vibrate();
            if (mAudioRecorderHelper != null) {
                state = STATE_END;
                byte[] bs = mAudioRecorderHelper.stopRecord();
                // stopRecord() 在 pcmToWav 异常时会返回 null；未判空直接 bs.length
                // 会在主线程抛 NPE，是"松手闪退"的最直接原因。
                if (bs == null || bs.length == 0) {
                    Log.w(TAG, "录音数据为空，跳过识别");
                    alert("没录到声音，请靠近麦克风重试");
                    feedback();
                    state = STATE_CANCEL;
                    return;
                }
                // 按住没说话：整段没有 120ms 以上的有效语音，直接不发识别请求。
                // 否则 SenseVoice / Whisper 会在纯静音上幻觉出 "Yeah."、"Thank you."
                // 这类短句并直接上屏。
                if (!mAudioRecorderHelper.lastHadSpeech()) {
                    Log.w(TAG, "整段无有效语音，跳过识别");
                    alert("没听到声音，请再说一次");
                    feedback();
                    state = STATE_CANCEL;
                    return;
                }
                final int wavLen = bs.length;
                final int sid = mSession;
                AiClient.AiCallback cb = new AiClient.AiCallback() {
                    @Override
                    public void onSuccess(String result) {
                        if (sid != mSession) {
                            Log.i(TAG, "丢弃过期识别结果(会话 " + sid + " != " + mSession + ")");
                            return;
                        }
                        Log.w(TAG, "onSuccess: " + result);
                        state = STATE_DONE;
                        if (TrimeService.getInstance() == null) return;
                        boolean s2t2 = Function.getPref(context).getBoolean("voice_input_s2t", false);
                        boolean s2t = !Rime.getRimeOption("simplification");
                        // 回调在 OkHttp 线程,不能直接碰 Lua 和输入连接
                        deliverResult(result, s2t2, s2t);
                    }

                    @Override
                    public void onFailure(Exception e) {
                        if (sid != mSession) return;   // 过期会话的失败不再弹提示
                        Log.w(TAG, "onFailure: " + (e == null ? "" : e.getMessage()));
                        state = STATE_ERROR;
                        feedback();
                        alert(e == null || e.getMessage() == null ? "语音识别失败" : e.getMessage());
                    }
                };
                // 本地引擎:不联网,直接把 WAV 交给 sherpa-onnx,复用同一套 cb/s2t/上屏链路。
                if (mLocalModelId != null) {
                    Log.i(TAG, "本地识别: " + mLocalModelId + ", " + wavLen + "B");
                    LocalAsrEngine.recognize(context, mLocalModelId, bs, cb);
                    return;
                }
                // 专用 ASR 模型(SenseVoice / whisper / ASR)走 multipart 转写,
                // 免费且不受 10 秒限制;多模态理解模型仍走 chat/completions。
                if (mAsrClient != null && mAsrClient.isTranscribeMode()) {
                    Log.i(TAG, "录音转写: " + wavLen + "B");
                    mAsrClient.transcribeAudio(bs, cb);
                } else if (mAsrClient != null) {
                    mAsrClient.recognizeAudio(bs, cb);
                }
                return;
            }
            if (vSpeech != null)
                vSpeech.stop();
            if (speech != null)
                speech.stopListening();
        } catch (Throwable t) {
            // 兜底：JNI/空指针/状态异常一律吞掉，只记日志，绝不打断输入法进程。
            Log.w(TAG, "stop failed (ignored)", t);
        }
    }

    public void destroy() {
        releaseEngine();
    }

    /** 窗口隐藏时用:停止识别,但保留对象和引擎,避免每次弹键盘都重新构造 */
    public void cancelSilently() {
        state = STATE_CANCEL;
        TrimeService svc = TrimeService.getInstance();
        if (svc != null) svc.hideVoiceIndicator();
        // 本地/AI 引擎走的是自建 AudioRecord：这里必须把录音停掉。
        // 否则隐藏键盘后麦克风一直被占用，下次复用同一个 Speech 时
        // startRecord() 因 isRecording=true 直接返回，而 stopRecord() 又会去
        // join 一个还在 read() 的线程，主线程卡死（安卓 9 上表现为闪退/ANR）。
        try {
            if (mAudioRecorderHelper != null) mAudioRecorderHelper.cancelRecording();
        } catch (Throwable ignored) { }
        try {
            if (vSpeech != null) vSpeech.cancel();
        } catch (Throwable ignored) { }
        try {
            if (speech != null) speech.cancel();
        } catch (Throwable ignored) { }
    }

    @Override
    public void onBeginningOfSpeech() {
        try {
            state = STATE_BEGIN;
            Log.i(TAG, "onBeginningOfSpeech");
        } catch (Throwable e) {
            Log.w(TAG, "onBeginningOfSpeech failed", e);
        }
    }

    @Override
    public void onBufferReceived(byte[] buffer) {
        //Log.i(TAG, "onBufferReceived: " + buffer);
    }

    @Override
    public void onEndOfSpeech() {
        try {
            state = STATE_END;
            Log.i(TAG, "onEndOfSpeech");
            TrimeService svc = TrimeService.getInstance();
            if (svc != null) svc.hideVoiceIndicator();
        } catch (Throwable e) {
            Log.w(TAG, "onEndOfSpeech failed", e);
        }
        //alert("正在识别...");
    }

    @Override
    public void onError(int errorCode) {
        try {
            state = STATE_ERROR;
            Log.w(TAG, "onError: " + errorCode + " " + getErrorText(errorCode));
            if (errorCode == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                // 权限其实有:系统识别服务首次绑定时的偶发误报,识别通常照常进行,
                // 弹「权限不足」反而误导,这里只记日志。
                if (hasAudioPermission()) return;
                alert("缺少录音权限，请在系统设置中授予");
                feedback();
                openPermissionSettings();
                return;
            }
            alert(getErrorText(errorCode));
            feedback();
        } catch (Throwable e) {
            Log.w(TAG, "onError failed", e);
        }
    }

    @Override
    public void onEvent(int arg0, Bundle arg1) {
        Log.i(TAG, "onEvent");
    }

    @Override
    public void onPartialResults(Bundle arg0) {
        Log.i(TAG, "onPartialResults");
    }

    @Override
    public void onReadyForSpeech(Bundle arg0) {
        try {
            state = STATE_READY;
            Log.i(TAG, "onReadyForSpeech");
            //alert("开始说话：");
            // 系统引擎不给"开始"提示音，统一用浮动声波提示
            TrimeService svc = TrimeService.getInstance();
            if (svc != null) svc.showVoiceIndicator();
            vibrate();
        } catch (Throwable e) {
            Log.w(TAG, "onReadyForSpeech failed", e);
        }
    }

    @Override
    public void onResults(Bundle results) {
        try {
            if (speech == null)
                return;
            //stop();
            state = STATE_DONE;
            //Log.i(TAG, "onResults"+results);
            if (TrimeService.getInstance() == null) return;
            ArrayList<String> matches = results == null ? null
                    : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            //String opencc_config = Function.getPref(context).getString("voice_input_s2t_config","none");
            boolean s2t2 = Function.getPref(context).getBoolean("voice_input_s2t", false);
            boolean s2t = !Rime.getRimeOption("simplification");
            if (matches != null && !matches.isEmpty()) {
                // EXTRA_MAX_RESULTS=1,取第一条即可;全遍历会把多个候选连在一起上屏
                deliverResult(matches.get(0), s2t2, s2t);
            }
        } catch (Throwable e) {
            // 任何异常都不能穿透到 SpeechRecognizerImpl 的主线程 Handler,否则整个进程崩
            Log.w(TAG, "onResults failed", e);
        }
    }

    @Override
    public void onRmsChanged(float rmsdB) {
        //Log.i(TAG, "onRmsChanged: " + rmsdB);
    }

    private static String getErrorText(int errorCode) {
        String message;
        switch (errorCode) {
            case SpeechRecognizer.ERROR_AUDIO:
                message = "錄音錯誤";
                break;
            case SpeechRecognizer.ERROR_CLIENT:
                message = "客戶端錯誤";
                break;
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                message = "权限不足";
                break;
            case SpeechRecognizer.ERROR_NETWORK:
                message = "網絡錯誤";
                break;
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                message = "網絡超時";
                break;
            case SpeechRecognizer.ERROR_NO_MATCH:
                message = "未能識別";
                break;
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                message = "識別服務忙";
                break;
            case SpeechRecognizer.ERROR_SERVER:
                message = "服務器錯誤";
                break;
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                message = "無語音輸入";
                break;
            default:
                message = "未知錯誤";
                break;
        }
        return message;
    }

    public int getState() {
        return state;
    }


    @Override
    public void onReady() {
        onReadyForSpeech(null);
    }

    @Override
    public void onBegin() {
        onBeginningOfSpeech();
    }

    @Override
    public void onEnd() {
        onEndOfSpeech();
    }

    @Override
    public void onResult(String result) {
        try {
            if (vSpeech == null && speech == null)
                return;
            //stop();
            state = STATE_DONE;
            if (TrimeService.getInstance() == null) return;
            boolean s2t2 = Function.getPref(context).getBoolean("voice_input_s2t", false);
            boolean s2t = !Rime.getRimeOption("simplification");
            deliverResult(result, s2t2, s2t);
        } catch (Throwable e) {
            Log.w(TAG, "onResult failed", e);
        }
    }

    @Override
    public void onError(String msg) {
        try {
            state = STATE_ERROR;
            alert(msg);
            feedback();
        } catch (Throwable e) {
            Log.w(TAG, "onError(String) failed", e);
        }
    }
}
