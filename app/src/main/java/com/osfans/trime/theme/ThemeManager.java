/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.theme;

import static android.content.res.Configuration.UI_MODE_NIGHT_MASK;
import static android.content.res.Configuration.UI_MODE_NIGHT_YES;

import android.content.Context;
import android.content.res.Resources;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;

import com.androlua.LuaApplication;
import com.osfans.trime.AiClient;
import com.osfans.trime.BuildConfig;
import com.osfans.trime.Config;
import com.osfans.trime.Key;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.Rime;
import com.osfans.trime.core.DataManager;
import com.osfans.trime.enums.InlineModeType;
import com.osfans.trime.editor.LuaPatchManager;
import com.osfans.trime.util.Function;

import org.luaj.Globals;
import org.luaj.LuaTable;
import org.luaj.LuaValue;
import org.luaj.lib.ResourceFinder;
import org.luaj.lib.jse.JsePlatform;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

public class ThemeManager {

    private static final int mCandidateHeight = 48;
    private static final int mKeyboardHeight = 240;

    private static Globals mGlobals;
    private static LuaTable mColor;
    private static Style mStyle;
    private static String mThemeName;
    private static String mDefaultStyleName = "light";
    private static Vibrator vibrator;
    private static SoundPool mSoundPool;
    private static InlineModeType mInlineModeType = null;
    private static AiClient mAiClient;
    private static AiClient mAsrClient;
    private static AiClient mAsrClient2;

    public static ResourceFinder getFinder() {
        return mResourceFinder;
    }

    public static Globals getGlobals() {
        return mGlobals;
    }

    /** 主题工作室数据桥接：暴露当前配色表（配色脚本执行后的最终 LuaTable） */
    public static LuaTable getColor() {
        return mColor;
    }

    public static void vibrate(VibrationEffect ve) {
        if (vibrator == null) {
            Context context = LuaApplication.getInstance();
            if (context != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    VibratorManager vibratorManager = (VibratorManager) context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                    vibrator = vibratorManager.getDefaultVibrator();
                } else {
                    vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
                }
            }
        }
        if (vibrator != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(ve);
            }
        }
    }

    private final static ResourceFinder mResourceFinder = new ResourceFinder() {
        @Override
        public InputStream findResource(String name) {
            if (TextUtils.isEmpty(name)) {
                try {
                    return LuaApplication.getInstance().getAssets().open("themes/default/main.lua");
                } catch (Exception ioe) {
                    ioe.printStackTrace();
                }
                return null;
            }
            try {
                if (name.startsWith("themes/default/"))
                    return LuaApplication.getInstance().getAssets().open(name);
            } catch (Exception ioe) {
                ioe.printStackTrace();
            }
            try {
                if (new File(name).exists())
                    return new FileInputStream(name);
            } catch (Exception e) {
                e.printStackTrace();
            }
            try {
                File f = new File(Config.getThemeDir(), Config.getTheme() + "/" + name);
                if (f.exists())
                    return new FileInputStream(f);
            } catch (Exception e) {
                e.printStackTrace();
            }
            if (!name.endsWith(".lua"))
                return null;
            /*try {
                return LuaApplication.getInstance().getAssets().open("themes/default/"+name);
            } catch (Exception ioe) {
                ioe.printStackTrace();
            }*/
            return null;
        }

        @Override
        public String findFile(String filename) {
            if (TextUtils.isEmpty(filename))
                return null;
            if (filename.startsWith("/"))
                return filename;
            return new File(Config.getThemeDir(), filename).getAbsolutePath();
        }
    };

    public static void setTheme(String name) {
        Config.setTheme(name);
        loadTheme(name);
    }

    /**
     * 「主题/样式已更新，如果显示异常请清理补丁」这句提示的触发条件是：
     * sidecar 补丁头部记录的 base 文件 SHA-256 与当前 base 不一致。
     *
     * 对内置默认主题（assets/themes/default/...）来说，base 随 APK 一起被上游更新，
     * 几乎每次升级都会对不上，于是每次启动都弹一次，属于噪声而非真异常。
     *
     * 因此这里只在「非内置默认主题 + 非 managed sidecar」时保留提示：
     * managed sidecar 是编辑器自动生成的，本该跟着 base 重生成，不提示才是对的。
     *
     * 路径形态：
     *   主题 themes/<名>/main.lua
     *   样式 themes/<主题名>/styles/<样式名>/main.lua
     * 两者的第一层目录都是主题名，所以统一按「themes/ 之后的第一段」判断。
     */
    private static boolean shouldWarnThemeUpdated(File base) {
        try {
            if (base == null || !base.isFile()) return false;
            String patch = LuaPatchManager.read(base);
            // managed sidecar（编辑器自动生成）随 base 重生成是正常行为，不提示
            if (LuaPatchManager.isManaged(patch)) return false;
            // 内置默认主题：base 随 APK 更新，指纹变化属预期，不提示
            return !isBuiltinDefault(base);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 该 base 文件是否属于内置默认主题（主题本体或其下任意样式）。 */
    private static boolean isBuiltinDefault(File base) {
        String root = new File(Config.getThemeDir()).getAbsolutePath();
        String path = base.getAbsolutePath();
        if (!path.startsWith(root)) {
            // 没落在数据目录里（走 assets 相对路径），按内置默认处理
            return true;
        }
        String rest = path.substring(root.length());
        while (rest.startsWith("/") || rest.startsWith("\\")) rest = rest.substring(1);
        int cut = rest.indexOf('/');
        int cut2 = rest.indexOf('\\');
        if (cut < 0 || (cut2 >= 0 && cut2 < cut)) cut = cut2;
        String themeName = cut < 0 ? rest : rest.substring(0, cut);
        return "default".equals(themeName);
    }

    /** Reloading inherited settings must never turn them into explicit overrides. */
    public static void loadTheme(String name) {
        mStyle = null;
        mThemeName = name;
        mDefaultStyleName = "light";
        clearSound();
        mGlobals = JsePlatform.standardGlobals();
        mGlobals.finder = mResourceFinder;
        try {
            File baseFile = new File(Config.getThemeDir(name), "main.lua");
            if (!baseFile.isFile()) baseFile = new File("main.lua");
            final File base = baseFile;
            LuaValue func = mGlobals.loadfilex(base.isFile() ? base.getAbsolutePath() : "main.lua");
            if (func.isfunction()) {
                func.call();
                try { LuaPatchManager.applyFile(mGlobals, mGlobals, base,
                        () -> { if (shouldWarnThemeUpdated(base)) sendMsg(LuaPatchManager.updateMessage("主题")); }); }
                catch (Exception e) { sendMsg("主题补丁: " + e); }
            } else {
                sendMsg("setTheme " + func.tojstring());
                func = mGlobals.loadfilex("themes/default/main.lua");
                if (func.isfunction())
                    func.call();
            }
        } catch (Exception e) {
            sendMsg("setTheme " + e.toString());
        }
        mDefaultStyleName = mGlobals.get("style").optjstring("light");
        String styleName = Config.getStyle(name, Config.getKeyboardState(), mDefaultStyleName);
        loadStyle(styleName);
        Key.presetKeys = getPresetKeys();
        loadAiClient();
        loadAsrClient();
        loadAsrClient2();
        //Style candidate = getStyle().getStyle("candidate");
        //Rime.setRimeOption("_hide_candidate",!candidate.get("show").optboolean(true));
        //Style comment = getStyle().getStyle("candidate").getStyle("comment");
        //Rime.setRimeOption("_hide_comment",!comment.get("show").optboolean(true));
    }

    public static void sendMsg(String s) {
        TrimeService trime = TrimeService.getInstance();
        if (trime != null)
            trime.sendMsg(s);
    }

    public static String getDefaultStyle(String theme) {
        return theme.equals(mThemeName) ? mDefaultStyleName : "light";
    }

    public static void setStyle(String name) {
        Config.setStyle(name);
        loadStyle(name);
    }

    public static void loadStyle(String name) {
        mStyle = null;
        mInlineModeType = null;
        clearSound();
        mColor = new LuaTable(mGlobals);
        LuaTable mt = new LuaTable(mGlobals);
        mt.set("__index", mGlobals);
        mColor.setmetatable(mt);
        String path = "styles/" + name + "/main.lua";
        try {
            File baseFile = new File(Config.getStyleDir(name), "main.lua");
            if (!baseFile.isFile()) baseFile = new File(path);
            final File base = baseFile;
            LuaValue func = mGlobals.loadfilex(base.isFile() ? base.getAbsolutePath() : path, mColor);
            if (func.isfunction()) {
                func.call();
                try { LuaPatchManager.applyFile(mGlobals, mColor, base,
                        () -> { if (shouldWarnThemeUpdated(base)) sendMsg(LuaPatchManager.updateMessage("样式")); }); }
                catch (Exception e) { sendMsg("配色补丁: " + e); }
                return;
            } else {
                sendMsg("setStyle " + func.tojstring());
            }
        } catch (Exception e) {
            sendMsg("setStyle " + e);
        }
        try {
            LuaValue func = mGlobals.loadfilex("themes/default/styles/light/main.lua", mColor);
            if (func.isfunction()) {
                func.call();
            }
        } catch (Exception e) {
            Log.e("theme", "setStyle: " + e);
        }
    }

    public static Style getStyle() {
        if (mStyle == null)
            mStyle = new Style(mColor);
        return mStyle;
    }

    public static int getHeight() {
        if (isCandidateHidden())
            return getStyle().getSize("height", mCandidateHeight + mKeyboardHeight) - getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) - getStyle().getStyle("candidate").getSize("height", mCandidateHeight) + getKeyboardHeight();
        return getStyle().getSize("height", mCandidateHeight + mKeyboardHeight) - getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) - getStyle().getStyle("candidate").getSize("height", mCandidateHeight) + getKeyboardHeight() + getCandidateHeight();
    }

    public static int getContentHeight() {
        if (isCandidateHidden())
            return getKeyboardHeight();
        return getCandidateHeight() + getKeyboardHeight();
    }

    public static int getRawContentHeight() {
        if (isCandidateHidden())
            return getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight);
        return getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) + getStyle().getStyle("candidate").getSize("height", mCandidateHeight);
    }

    public static boolean isCandidateHidden() {
        return !Config.isStyleStateEnabled(getStyle().getStyle("candidate").getBoolean("show", true),
                Rime.getRimeOption("_hide_candidate"));
    }

    public static int getCandidateHeight() {
        return (int) (getStyle().getStyle("candidate").getSize("height", mCandidateHeight) * Math.min(1, Config.getKeyboardHeightScale()));
    }

    public static int getKeyboardHeight() {
        return (int) (getStyle().getStyle("keyboard").getSize("height", mKeyboardHeight) * Config.getKeyboardHeightScale());
    }

    public static InlineModeType getInlinePreedit() {
        if (mInlineModeType != null)
            return mInlineModeType;
        switch (mStyle.getStyle("preedit").getString("inline", "none")) {
            case "preview":
            case "true":
                mInlineModeType = InlineModeType.INLINE_PREVIEW;
                break;
            case "preedit":
            case "composition":
                mInlineModeType = InlineModeType.INLINE_COMPOSITION;
                break;
            case "input":
                mInlineModeType = InlineModeType.INLINE_INPUT;
                break;
            default:
                mInlineModeType = InlineModeType.INLINE_NONE;
                break;
        }
        return mInlineModeType;
    }

    private static final DisplayMetrics mDisplayMetrics = Resources.getSystem().getDisplayMetrics();

    public static int dp2px(float f) {
        return (int) (TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, f, mDisplayMetrics));
    }


    public static LuaValue getPresetKeys() {
        LuaTable keys = mGlobals.get("preset_keys").opttable(new LuaTable());
        LuaTable env = new LuaTable();
        try {
            env.setmetamethod("__index", mGlobals);
            LuaValue func = mGlobals.loadfilex("themes/default/main.lua", env);
            if (func.isfunction())
                func.call();
        } catch (Exception e) {
            e.printStackTrace();
            return keys;
        }
        if (env.rawget("preset_keys").istable())
            keys.setmetamethod("__index", env.get("preset_keys").opttable(new LuaTable()));
        return keys;
    }

    public static String getActionLabel(String key, String def) {
        LuaValue action = mGlobals.get("action_labels");
        if (!action.istable())
            return def;
        return action.get(key).optjstring(def);
    }

    public static int getDialogTheme() {
        if ((LuaApplication.getInstance().getResources().getConfiguration().uiMode & UI_MODE_NIGHT_MASK) == UI_MODE_NIGHT_YES) {
            return android.R.style.Theme_DeviceDefault_Dialog_Alert;
        } else {
            return android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        }
    }

    public static String getKeyboard(String id) {
        String theme = Config.getTheme();
        return KeyboardResolver.resolve(new File(Config.getThemeDir(theme)), id, Config.getKeyboardState(),
                Config.getKeyboardPreference(theme, id, Config.getKeyboardState()),
                mGlobals == null ? LuaValue.NIL : mGlobals.get("get_keyboard"), getKeyboardAlphabet(id)).id;
    }

    public static String getKeyboardAlphabet(String schema) {
        TrimeService service = TrimeService.getInstance();
        synchronized (Rime.class) {
            boolean ready = service != null && service.getRime() != null && service.getRime().isReady();
            return KeyboardResolver.alphabet(schema, new File(Config.getUserDataDir()), DataManager.getSharedDataDir(), ready);
        }
    }

    public static int loadSound(String soundPath) {
        Log.w("theme", "loadSound: " + soundPath);
        if (mSoundPool == null) {
            AudioAttributes attributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA) // 提示音类型
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            mSoundPool = new SoundPool.Builder()
                    .setMaxStreams(5) // 允许同时播放 5 个声音（防止连打时截断）
                    .setAudioAttributes(attributes)
                    .build();
            mSoundPool.setOnLoadCompleteListener(new SoundPool.OnLoadCompleteListener() {
                @Override
                public void onLoadComplete(SoundPool soundPool, int sampleId, int status) {
                    //if (status != 0) {
                    // status 为 0 表示成功，非 0 表示失败
                    Log.e("SoundHelper", "加载失败！ID: " + sampleId + " 状态码: " + status);
                    //}
                }
            });
        }
        // 检查文件是否存在
        java.io.File file = new java.io.File(soundPath);
        if (!file.exists()) {
            Log.e("SoundHelper", "文件根本不存在: " + soundPath);
            return -1;
        }
        return mSoundPool.load(soundPath, 1);
    }

    public static void play(int soundId) {
        if (mSoundPool != null && soundId > 0) {
            // 参数依次为：左声道、右声道、优先级、循环、速率
            mSoundPool.play(soundId, 1.0f, 1.0f, 1, 0, 1.0f);
        }
    }

    public static void clearSound() {
        if (mSoundPool != null) {
            mSoundPool.release();
            mSoundPool = null;
        }
    }

    public static Object callFunction(String s, Object... args) {
        if (mGlobals == null)
            return null;
        LuaValue f = mGlobals.get(s);
        if (f.isfunction()) {
            try {
                return f.jcall(args);
            } catch (Throwable e) {
                // 主题脚本里的 Lua 错误(如 attempt to index nil)原来会直接穿透
                // 到调用方所在的主线程,变成 FATAL EXCEPTION 让输入法崩掉。
                // 这里统一吞掉并记录:message 里带 chunk 和行号,方便定位。
                Log.e("ThemeManager", "callFunction " + s + " failed: " + e.getMessage(), e);
                return null;
            }
        }
        return null;
    }


    private static void loadAiClient() {
        mAiClient = null;
        LuaValue aiConfig = mGlobals.get("ai_config");
        if (aiConfig.istable()) {
            LuaValue base_url = aiConfig.get("base_url");
            if (!base_url.isstring() || base_url.length() == 0)
                return;
            LuaValue model = aiConfig.get("model");
            if (!model.isstring() || model.length() == 0)
                return;
            LuaValue key = aiConfig.get("key");
            if (!key.isstring() || key.length() == 0)
                return;
            LuaValue mSystemPrompt = aiConfig.get("system_prompt");
            LuaValue mExtraParams = aiConfig.get("extra_params");

            mAiClient = new AiClient(base_url.tojstring(), key.tojstring());
            mAiClient.setModel(model.tojstring());
            if (mSystemPrompt.isstring() && mSystemPrompt.length() > 0) {
                mAiClient.setSystemPrompt(mSystemPrompt.tojstring());
            }
            if (mExtraParams.isstring()) {
                mAiClient.setExtraParams(mExtraParams.tojstring());
            } else if (mExtraParams.istable()) {
                mAiClient.setExtraParams(org.luaj.android.json.encode(mExtraParams));
            }
        }
    }

    private static void loadAsrClient() {
        mAsrClient = buildAsrClient("asr_config");
    }

    /** 第二套 ASR 配置,供语音引擎里的 ai2 选项使用;与 ai_config(聊天)完全隔离 */
    private static void loadAsrClient2() {
        mAsrClient2 = buildAsrClient("asr_config2");
    }

    /** 从主题里的某份 ASR 配置表创建 client;表缺失或字段不全返回 null(该引擎选项就不显示) */
    private static AiClient buildAsrClient(String tableName) {
        LuaValue aiConfig = mGlobals.get(tableName);
        if (!aiConfig.istable()) return null;
        LuaValue base_url = aiConfig.get("base_url");
        if (!base_url.isstring() || base_url.length() == 0) return null;
        LuaValue model = aiConfig.get("model");
        if (!model.isstring() || model.length() == 0) return null;
        LuaValue key = aiConfig.get("key");
        if (!key.isstring() || key.length() == 0) return null;
        LuaValue mSystemPrompt = aiConfig.get("system_prompt");
        LuaValue mPrompt = aiConfig.get("prompt");
        LuaValue mExtraParams = aiConfig.get("extra_params");
        // name:引擎在语音设置列表里显示的自定义名称;留空则 AiClient 按模型/URL 兜底
        LuaValue name = aiConfig.get("name");

        AiClient client = new AiClient(base_url.tojstring(), key.tojstring());
        client.setModel(model.tojstring());
        if (name.isstring() && name.length() > 0) client.setName(name.tojstring());
        // 可选:api="transcriptions" 强制走 /audio/transcriptions;
        // 留空则按模型名自动判断(SenseVoice / whisper / ASR 视为专用识别模型)
        LuaValue api = aiConfig.get("api");
        if (api.isstring() && api.length() > 0) {
            client.setTranscribeMode(api.tojstring().toLowerCase().contains("transcri"));
        }
        if (mPrompt.isstring() && mPrompt.length() > 0) {
            client.setPrompt(mPrompt.tojstring());
        }
        if (mSystemPrompt.isstring() && mSystemPrompt.length() > 0) {
            client.setSystemPrompt(mSystemPrompt.tojstring());
        }
        if (mExtraParams.isstring()) {
            client.setExtraParams(mExtraParams.tojstring());
        } else if (mExtraParams.istable()) {
            client.setExtraParams(org.luaj.android.json.encode(mExtraParams));
        }
        return client;
    }

    public static AiClient getAiClient() {
        return mAiClient;
    }

    public static AiClient getAsrClient() {
        return mAsrClient;
    }

    public static AiClient getAsrClient2() {
        return mAsrClient2;
    }

    /**
     * 按语音引擎存储值取对应 client:
     *   "ai1"  → 第一套 asr_config
     *   "ai2"  → 第二套 asr_config2
     * 其它值返回 null(由 Speech 走 vivo/系统默认分支)。
     */
    public static AiClient getAsrClientForEngine(String engine) {
        if ("ai1".equals(engine) || "ai".equals(engine)) return mAsrClient;       // "ai" 为旧值,兼容映射到第一套
        if ("ai2".equals(engine) || "ai语音引擎".equals(engine)) return mAsrClient2; // "ai语音引擎" 为旧值,映射到第二套
        return null;
    }

    /** 供外部(如 Speech)在主题配置变化后强制重建 ASR 客户端(两套一起重建) */
    public static void reloadAsrClient() {
        if (mGlobals != null) {
            loadAsrClient();
            loadAsrClient2();
        }
    }

    /**
     * 返回两份 ASR 配置关键字段的签名字符串,供 Speech 在 start() 时比对,
     * 任一配置变化就触发两套 client 重建,实现即时生效。
     */
    public static String getAsrConfigSignature() {
        if (mGlobals == null) return "";
        StringBuilder sb = new StringBuilder();
        String[] keys = {"type", "base_url", "model", "key", "name", "api", "prompt", "system_prompt"};
        for (String table : new String[]{"asr_config", "asr_config2"}) {
            LuaValue cfg = mGlobals.get(table);
            sb.append('[').append(table).append(']');
            if (cfg.istable()) {
                for (String k : keys) {
                    LuaValue v = cfg.get(k);
                    sb.append(k).append('=').append(v.isstring() ? v.tojstring() : v.typename()).append(';');
                }
            } else {
                sb.append("none");
            }
        }
        return sb.toString();
    }
}
