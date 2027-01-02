/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.dialog;


import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.provider.Settings;
import android.speech.RecognitionService;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.androlua.LuaApplication;
import com.osfans.trime.AiClient;
import com.osfans.trime.speech.LocalAsrEngine;
import com.osfans.trime.speech.LocalModelManager;
import com.osfans.trime.TrimeService;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class VoiceInputDialog {
    private final AlertDialog mDig;

    public VoiceInputDialog(Context context) {
        // label 是列表里显示的文字,value 是写进 recognition_service 的值。
        // 两套 ASR 引擎按主题里的配置动态列出:配了 asr_config/asr_config2 就各显示一项,
        // 都没配就不显示。名称取 config.name（没配则按模型前缀/URL 根名兜底），
        // 括号里保持不变，仍是该配置当前的“转写/多模态”模式。
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<String> values = new ArrayList<>();

        String defLabel = "系统默认";
        String defTitle = labelOfComponent(context, resolveDefaultComponent(context));
        if (!TextUtils.isEmpty(defTitle)) {
            defLabel = "系统默认（" + defTitle + "）";
        }
        labels.add(defLabel);
        values.add("默认");

        labels.add("vivo 语音");
        values.add("vivo");

        // ai1 = 第一套 asr_config,ai2 = 第二套 asr_config2;各自配置了才列出
        // 名称按各自 config.name 显示（缺省回退 ai1/ai2），括号里的模式标注保持不变
        AiClient asr1 = ThemeManager.getAsrClient();
        AiClient asr2 = ThemeManager.getAsrClient2();
        if (asr1 != null) {
            String n1 = asr1.getDisplayName();
            labels.add((TextUtils.isEmpty(n1) ? "ai1" : n1) + "（" + modeLabel(asr1) + "）");
            values.add("ai1");
        }
        if (asr2 != null) {
            String n2 = asr2.getDisplayName();
            labels.add((TextUtils.isEmpty(n2) ? "ai2" : n2) + "（" + modeLabel(asr2) + "）");
            values.add("ai2");
        }

        // 本地引擎(sherpa-onnx):列出已定义的模型,标记是否已下载;缺库时给出提示项
        if (LocalAsrEngine.available()) {
            for (LocalModelManager.ModelSpec spec : LocalModelManager.specs()) {
                boolean ready = LocalModelManager.isReady(context, spec.id);
                labels.add("本地·" + spec.label + (ready ? "  ✓已下载" : "  ○未下载"));
                values.add("local:" + spec.id);
            }
        } else {
            labels.add("本地引擎（未集成 sherpa-onnx 库）");
            values.add("local:__unavailable__");
        }

        // 列出系统里所有实现了 RecognitionService 的引擎(小爱、讯飞、Google、搜狗等)
        Set<String> seen = new HashSet<>();
        for (String[] e : listRecognitionServices(context.getPackageManager())) {
            String key = e[1] + "/" + e[2];
            if (!seen.add(key)) continue;
            String label = e[0];
            for (String used : labels) {
                if (used.equals(label)) {          // 同名不同包(如两家都叫"语音服务")
                    label = label + " · " + e[1];
                    break;
                }
            }
            labels.add(label);
            values.add(e[0] + "/" + e[1] + "/" + e[2]);
        }

        String name = Function.getPref(context).getString("recognition_service", "vivo");
        int idx = values.indexOf(name);
        if (idx < 0 && !TextUtils.isEmpty(name)) {
            // 旧版本存下的值(比如显示名或已卸载的引擎):原样列出,避免选中项错位
            labels.add(name + "（当前设置）");
            values.add(name);
            idx = values.size() - 1;
        }
        if (idx < 0) idx = 0;

        final String[] mValues = values.toArray(new String[0]);
        final String[] mEngines = labels.toArray(new String[0]);
        final int currentIdx = idx;

        // 标题区：主标题 + 一行「静音自动结束」设置。
        // 该参数对本地引擎和 AI 引擎（ai1/ai2）都生效（两者都走整段录音识别），
        // vivo/系统引擎由系统自己判停，所以不放进引擎列表，免得被当成一个引擎。
        final LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.VERTICAL);
        int padH = dp(context, 24);
        header.setPadding(padH, dp(context, 20), padH, dp(context, 6));

        TextView titleView = new TextView(context);
        titleView.setText("语音识别引擎");
        titleView.setTextSize(20);
        titleView.setTextColor(themeColor(context, android.R.attr.textColorPrimary, 0xFF212121));
        header.addView(titleView);

        final TextView silenceView = new TextView(context);
        silenceView.setText(silenceLabel(context));
        silenceView.setTextSize(13);
        silenceView.setTextColor(themeColor(context, android.R.attr.colorAccent, 0xFF1565C0));
        silenceView.setPadding(0, dp(context, 6), 0, 0);
        silenceView.setClickable(true);
        header.addView(silenceView);

        final AlertDialog dig = new AlertDialog.Builder(context)
                .setCustomTitle(header)
                .setSingleChoiceItems(mEngines, idx, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String chosen = mValues[which];
                        // 本地引擎未就绪：先弹窗说明（体积/联网/手动放置），确认后才下载，
                        // 并给出进度、可随时取消。不要用 Toast 一句话带过。
                        if (chosen.startsWith("local:") && !"local:__unavailable__".equals(chosen)) {
                            final String id = chosen.substring("local:".length());
                            if (!LocalModelManager.isReady(context, id)) {
                                // 选中态先还原，等模型就绪后再真正切换引擎
                                if (dialog instanceof AlertDialog) {
                                    ((AlertDialog) dialog).getListView().setItemChecked(currentIdx, true);
                                }
                                showLocalModelDialog(context, id, dialog);
                                return;
                            }
                        } else if ("local:__unavailable__".equals(chosen)) {
                            Toast.makeText(context, "当前 APK 未集成 sherpa-onnx，请换用带本地引擎的版本", Toast.LENGTH_LONG).show();
                            return;
                        }
                        Function.saveString(LuaApplication.getInstance(), "recognition_service", chosen);
                        // 立即让已运行的输入法重建语音引擎,不必重启键盘/输入法。
                        // 输入法服务未运行时 getInstance() 为 null,下次启动创建 Speech 时会读到新配置。
                        TrimeService svc = TrimeService.getInstance();
                        if (svc != null) svc.applySpeechEngineChange();
                        dialog.dismiss();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();

        mDig = dig;
        silenceView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSilencePicker(context, silenceView);
            }
        });
    }

    /**
     * 本地模型未就绪时的说明 / 下载弹窗。
     * 模型 150MB 级，必须让用户先知道体积、联网时机和手动放置方式，
     * 下载过程要能看到百分比，并且能取消（中断连接，不用等下一块数据）。
     */
    private static void showLocalModelDialog(final Context context, final String id,
                                             final DialogInterface engineDialog) {
        final LocalModelManager.ModelSpec spec = LocalModelManager.find(id);
        String label = spec == null ? id : spec.label;

        final boolean[] downloading = {false};
        final int[] lastPercent = {-1};

        final AlertDialog d = new AlertDialog.Builder(context)
                .setTitle("本地语音模型 · " + label)
                .setMessage("这个引擎完全在本机运行，音频不会上传。\n\n"
                        + "首次使用需要下载模型（约 150 MB），只有下载时需要联网；"
                        + "装好后飞行模式也能用。\n\n"
                        + "也可以手动把模型文件夹或 ZIP 放到 Download/sherpa_models/ 下，"
                        + "程序会优先从本机导入，不再联网。")
                .setPositiveButton("下载", null)
                .setNegativeButton("取消", null)
                .create();

        // 点外部不关闭；按返回键关闭时视为取消，别让下载在后台悄悄继续
        d.setCanceledOnTouchOutside(false);
        d.setOnCancelListener(di -> {
            if (downloading[0]) LocalModelManager.cancel(id);
        });

        d.setOnShowListener(x -> {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (downloading[0]) {
                    // 下载中：取消
                    LocalModelManager.cancel(id);
                    return;
                }
                downloading[0] = true;
                lastPercent[0] = -1;
                d.setMessage("正在准备模型…");
                d.getButton(AlertDialog.BUTTON_POSITIVE).setText("取消下载");
                d.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);

                LocalModelManager.ensure(context, id, new LocalModelManager.Callback() {
                    @Override
                    public void onProgress(int p) {
                        if (p == lastPercent[0]) return;
                        lastPercent[0] = p;
                        d.setMessage(p >= 92 ? "正在解压并校验模型…"
                                : "正在下载模型… " + Math.max(0, Math.min(100, p)) + "%");
                    }

                    @Override
                    public void onSuccess(String m) {
                        downloading[0] = false;
                        // 就绪后才真正切换引擎，避免“选了但用不了”
                        Function.saveString(LuaApplication.getInstance(),
                                "recognition_service", "local:" + id);
                        TrimeService svc = TrimeService.getInstance();
                        if (svc != null) svc.applySpeechEngineChange();
                        d.dismiss();
                        if (engineDialog != null) engineDialog.dismiss();
                        Toast.makeText(context, m, Toast.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onFailure(String m) {
                        downloading[0] = false;
                        boolean cancelled = LocalModelManager.CANCELLED.equals(m);
                        d.setMessage(cancelled
                                ? "已取消下载，模型未安装，本地引擎暂时不可用。"
                                : "下载失败：" + m + "\n\n可以重试，或手动把模型放到 "
                                + "Download/sherpa_models/ 下再选。");
                        d.getButton(AlertDialog.BUTTON_POSITIVE)
                                .setText(cancelled ? "重新下载" : "重试");
                        d.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                    }
                });
            });

            d.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
                if (downloading[0]) LocalModelManager.cancel(id);
                d.dismiss();
            });
        });
        d.show();
    }

    /** 静音自动结束的当前设置文案 */
    private static String silenceLabel(Context context) {
        int ms = 1500;
        try {
            ms = Function.getPref(context).getInt("voice_silence_timeout_ms", 1500);
        } catch (Throwable ignored) {
        }
        if (ms <= 0) return "静音不自动结束（本地/AI 引擎有效）";
        return String.format(java.util.Locale.US, "静音 %.1f 秒结束（本地/AI 引擎有效）", ms / 1000f);
    }

    /** dp → px */
    private static int dp(Context context, int v) {
        return Math.round(v * context.getResources().getDisplayMetrics().density);
    }

    /** 取主题里的颜色属性，取不到时用兜底色 */
    private static int themeColor(Context context, int attr, int fallback) {
        try {
            TypedValue tv = new TypedValue();
            if (context.getTheme().resolveAttribute(attr, tv, true)) {
                if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT
                        && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                    return tv.data;
                }
                if (tv.resourceId != 0) {
                    return context.getResources().getColor(tv.resourceId);
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    /** 二级弹窗：选择静音判停时长；选完只刷新标题行，不关掉引擎列表 */
    private static void showSilencePicker(final Context context, final TextView labelView) {
        final int[] values = {0, 1000, 1500, 2000, 3000};
        final String[] names = {"关闭（说完点一下结束）", "1.0 秒", "1.5 秒", "2.0 秒", "3.0 秒"};
        int cur = 1500;
        try {
            cur = Function.getPref(context).getInt("voice_silence_timeout_ms", 1500);
        } catch (Throwable ignored) {
        }
        int checked = 2;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == cur) checked = i;
        }
        new AlertDialog.Builder(context)
                .setTitle("静音多久自动结束录音（本地 / AI 引擎）")
                .setSingleChoiceItems(names, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        Function.getPref(context).edit()
                                .putInt("voice_silence_timeout_ms", values[which]).apply();
                        Toast.makeText(context, "已设为" + names[which] + "，下次录音生效",
                                Toast.LENGTH_SHORT).show();
                        labelView.setText(silenceLabel(context));
                        d.dismiss();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 选项括号里的模式说明:专用转写 / 多模态,跟随 client 实际判定的模式 */
    private static String modeLabel(AiClient client) {
        return client.isTranscribeMode() ? "转写" : "多模态";
    }

    /**
     * 系统当前选定的默认识别服务,格式 "包名/类名";读不到返回 null。
     */
    private static String resolveDefaultComponent(Context context) {
        try {
            String s = Settings.Secure.getString(context.getContentResolver(), "voice_recognition_service");
            return TextUtils.isEmpty(s) ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private static String labelOfComponent(Context context, String component) {
        if (TextUtils.isEmpty(component)) return null;
        try {
            ComponentName cn = ComponentName.unflattenFromString(component);
            if (cn == null) return null;
            PackageManager pm = context.getPackageManager();
            Intent intent = new Intent(RecognitionService.SERVICE_INTERFACE).setComponent(cn);
            //noinspection deprecation
            ResolveInfo ri = pm.resolveService(intent, 0);
            if (ri == null) return null;
            CharSequence t = ri.loadLabel(pm);
            return TextUtils.isEmpty(t) ? cn.getPackageName() : t.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 返回 [显示名, 包名, 服务类名] 列表。
     */
    private static List<String[]> listRecognitionServices(PackageManager pm) {
        List<String[]> out = new ArrayList<>();
        try {
            Intent intent = new Intent(RecognitionService.SERVICE_INTERFACE);
            // 必须用 0 而不是 MATCH_DEFAULT_ONLY:
            // 很多厂商自带的识别服务(小米小爱等)没有声明 CATEGORY_DEFAULT,
            // 带上 MATCH_DEFAULT_ONLY 就被过滤掉,列表里永远看不到。
            //noinspection deprecation
            List<ResolveInfo> infos = pm.queryIntentServices(intent, 0);
            if (infos == null) return out;
            for (ResolveInfo ri : infos) {
                ServiceInfo si = ri.serviceInfo;
                if (si == null) continue;
                CharSequence title = ri.loadLabel(pm);
                String label = TextUtils.isEmpty(title) ? si.packageName : title.toString();
                out.add(new String[]{label, si.packageName, si.name});
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return out;
    }

    public void show() {
        mDig.show();
    }
}
