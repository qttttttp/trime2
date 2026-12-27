/*
 * r27.69：设置页「切换输入法」状态卡片下方的工具快捷栏（独立文件，不触碰上游代码）。
 * 3 列 × 2 行共 6 个按钮，纯文字无图标；每个按钮高度固定为两行文字。
 * 标题「常用工具」右侧带三点(⋮)入口，点击打开工具管理页(ToolActivity)。
 * 六个按钮为纯文字(无图标)，三点入口改横向三点(ic_baseline_more_horiz_24)。
 * 取值：init.lua 里 show=true 的固定显示；有最近使用时 show 最多 5 个、留 1 位给最近使用；
 * 都没有则按目录顺序补足；一个工具都没有时整栏隐藏。
 * 只做纯文本读取与脚本启动，绝不执行工具里的 Lua 代码。
 */
package com.osfans.trime;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.androlua.LuaActivity;
import com.androlua.LuaApplication;
import com.osfans.trime.ui.HomeAppearance;
import com.osfans.trime.ui.HomeCardView;

import java.io.File;
import java.util.List;

public class RecentToolsBar extends LinearLayout {

    private static final int BUTTON_COUNT = 6;
    private final Context mContext;
    private final HomeAppearance a;
    private String mToolsDir;

    public RecentToolsBar(Context context) {
        this(context, new HomeAppearance(context, false));
    }

    /** 0.9.1 卡片式设置页专用构造：复用 HomeAppearance 的视觉令牌，与下方卡片一致。 */
    public RecentToolsBar(Context context, HomeAppearance a) {
        super(context);
        mContext = context;
        this.a = a;
        setOrientation(LinearLayout.VERTICAL);
        try {
            mToolsDir = LuaApplication.getInstance().getLuaExtDir("tools");
        } catch (Throwable e) {
            mToolsDir = null;
        }
        refresh();
    }

    /** 重新读取 show / 历史并重建按钮；由 PrefLauncher.onResume 调用。 */
    public void refresh() {
        removeAllViews();
        List<String> tools = ToolHistory.resolveGrid(mToolsDir, BUTTON_COUNT);
        if (tools.isEmpty()) {
            // 没有任何工具：整栏（含标题）不显示
            setVisibility(View.GONE);
            return;
        }
        setVisibility(View.VISIBLE);

        // 标题行：左侧「常用工具」标题 + 右侧三点(⋮)管理入口，样式与 PrefLauncher.section() 保持一致
        LinearLayout titleRow = new LinearLayout(mContext);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = a.text("常用工具", 17, a.ink, true);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);

        // 三点按钮：点击打开工具管理页（与主页右上角「工具管理」同一入口）
        android.widget.ImageView more = HomeCardView.icon(mContext, R.drawable.ic_baseline_more_horiz_24, a.muted);
        more.setContentDescription("工具管理");
        more.setPadding(a.dp(8), a.dp(6), 0, a.dp(6));
        a.clickable(more, a.surface, 12, 0, v -> openToolManager());
        titleRow.addView(more, new LinearLayout.LayoutParams(a.dp(28), a.dp(28)));

        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2);
        tp.topMargin = a.dp(18);
        tp.bottomMargin = a.dp(10);
        addView(titleRow, tp);

        // 三列两行：每三个按钮一行；按钮高度固定为两行文字(72dp)，长名换行成两行、短名垂直居中
        for (int i = 0; i < tools.size(); i += 3) {
            LinearLayout row = new LinearLayout(mContext);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBaselineAligned(false);
            for (int j = 0; j < 3 && i + j < tools.size(); j++) {
                final String name = tools.get(i + j);
                String label = ToolHistory.displayName(mToolsDir, name);
                TextView btn = a.text(label, 14, a.ink, true);
                btn.setGravity(Gravity.CENTER);
                btn.setMaxLines(2);   // 固定两行文字高度：长名换行、最多两行
                btn.setEllipsize(android.text.TextUtils.TruncateAt.END);
                btn.setPadding(a.dp(6), a.dp(6), a.dp(6), a.dp(6));
                a.clickable(btn, a.surface, 16, a.outline, v -> openTool(name));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, a.dp(72), 1);
                if (j > 0) lp.setMarginStart(a.dp(8));
                row.addView(btn, lp);
            }
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
            rp.bottomMargin = a.dp(8);
            addView(row, rp);
        }
    }

    /** 三点按钮：打开工具管理页（ToolActivity），与主页右上角「工具管理」入口一致。 */
    private void openToolManager() {
        try {
            mContext.startActivity(new Intent(mContext, ToolActivity.class));
        } catch (Exception e) {
            Toast.makeText(mContext, "打开工具管理失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void openTool(String name) {
        File main = new File(new File(mToolsDir, name), "main.lua");
        if (!main.isFile()) {
            Toast.makeText(mContext, "工具不存在：" + name, Toast.LENGTH_SHORT).show();
            return;
        }
        // 从快捷栏打开也算一次使用，置顶历史
        ToolHistory.record(mToolsDir, name);
        Intent intent = new Intent(mContext, LuaActivity.class);
        intent.setData(Uri.parse(main.getAbsolutePath()));
        // 设置页是普通 Activity：以 NEW_TASK 启动独立文档，行为与「工具」里一致
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
            intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        }
        try {
            mContext.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(mContext, "启动工具失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }
}
