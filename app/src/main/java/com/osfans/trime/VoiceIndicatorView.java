/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * 录音中的浮动提示：一颗半透明胶囊里几根声波条随节奏起伏，整体缓慢上下浮动。
 * 用来替代"开始/结束"提示音——不打断用户，也不会被麦克风录进去。
 *
 * <p>r27.223：胶囊右侧增加两样简易提示（替代原来那条"正在录音，静音 1.5 秒后自动结束"的 Toast）：
 * <ul>
 *   <li>静音倒计时数字：只显示数字本身，单位是"十分之一秒"（100ms），
 *       即 1500ms 的静音时长显示为 15 → 递减到 0；说话时回到满值，没开口时不显示；</li>
 *   <li>"按住"图标：真正按着语音键时（长按）在数字右侧画一个按下的小按键，
 *       点击式抬手后继续录音则不画——一眼能看出现在是"按住说话"还是"点击式"。</li>
 * </ul>
 *
 * <p>r27.224：错误 / 失败 / 取消不再弹 Toast、不再响提示音，改为在同一颗胶囊里
 * 显示一行文字（左侧一个小圆标）。胶囊宽度按文字自适应（{@code wrap_content}），
 * 超出屏幕宽度时自动截断加省略号。
 */
public class VoiceIndicatorView extends View {

    private static final int BAR_COUNT = 5;

    /** 声波条组的最小中心位置（dp）的一半：窄屏时保证条不会贴到胶囊左边缘 */
    private static final float BAR_AREA_DP = 54f;

    /** 普通录音态胶囊宽度（dp） */
    private static final float NORMAL_W_DP = 132f;
    /** 消息态最小/最大宽度（dp）；最大另受屏幕宽度 86% 限制 */
    private static final float MSG_MIN_W_DP = 88f;
    /** 胶囊高度（dp） */
    private static final float HEIGHT_DP = 44f;

    private static final float PAD_L_DP = 12f;
    private static final float PAD_R_DP = 12f;
    private static final float ICON_R_DP = 6.5f;
    private static final float ICON_GAP_DP = 7f;

    private final Paint mBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMarkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMsgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final float mDensity;

    private ValueAnimator mAnimator;
    private float mPhase;

    /** 倒计时数字文本（"" 表示不显示） */
    private String mCount = "";
    /** 是否正按住语音键 */
    private boolean mHolding;
    /** 消息文本（null 表示普通录音态） */
    private String mMessage;
    /** 消息是否为错误（决定圆标颜色/符号） */
    private boolean mError;

    public VoiceIndicatorView(Context context) {
        super(context);
        mDensity = getResources().getDisplayMetrics().density;
        // r27.224：胶囊改为半透明（75%），后面的键盘仍能透出来，不显得压屏
        mBgPaint.setColor(0xC0202124);
        mBarPaint.setColor(0xFFFFFFFF);
        mBarPaint.setStrokeCap(Paint.Cap.ROUND);
        mTextPaint.setColor(0xFFFFFFFF);
        mTextPaint.setTypeface(Typeface.MONOSPACE);
        mTextPaint.setTextSize(13f * mDensity);
        mTextPaint.setTextAlign(Paint.Align.RIGHT);
        mIconPaint.setColor(0xFFFFFFFF);
        mIconPaint.setStyle(Paint.Style.STROKE);
        mMarkPaint.setColor(0xFFFFFFFF);
        mMarkPaint.setTypeface(Typeface.DEFAULT_BOLD);
        mMarkPaint.setTextSize(10f * mDensity);
        mMarkPaint.setTextAlign(Paint.Align.CENTER);
        mMsgPaint.setColor(0xFFFFFFFF);
        mMsgPaint.setTextSize(12.5f * mDensity);
        mMsgPaint.setTextAlign(Paint.Align.LEFT);
        // 半透明底子上一圈极淡的白边，边界更清楚，也不抢内容
        mBorderPaint.setColor(0x33FFFFFF);
        mBorderPaint.setStyle(Paint.Style.STROKE);
        mBorderPaint.setStrokeWidth(1f * mDensity);
        setAlpha(0f);
        setVisibility(GONE);
        setClickable(false);
        setFocusable(false);
    }

    /** 普通录音开始：显示声波，清掉上一轮残留的数字与消息 */
    public void show() {
        mMessage = null;
        mError = false;
        mCount = "";
        mHolding = false;
        appear();
        requestLayout();
    }

    /** 显示一条消息（错误/失败/取消），替代 Toast */
    public void showMessage(String msg, boolean error) {
        if (msg == null || msg.isEmpty()) return;
        mMessage = msg;
        mError = error;
        mCount = "";
        mHolding = false;
        appear();
        // 文字长度变了，宽度要重新量（wrap_content 走 onMeasure）
        requestLayout();
    }

    /** 淡入并保证波浪动画在跑 */
    private void appear() {
        animate().cancel();
        setVisibility(VISIBLE);
        setAlpha(0f);
        setTranslationY(6f * mDensity);
        animate().alpha(1f).translationY(0f).setDuration(160).start();
        if (mAnimator == null) {
            mAnimator = ValueAnimator.ofFloat(0f, 1f);
            mAnimator.setDuration(1400);
            mAnimator.setRepeatCount(ValueAnimator.INFINITE);
            mAnimator.setInterpolator(new LinearInterpolator());
            mAnimator.addUpdateListener(a -> {
                mPhase = (float) a.getAnimatedValue();
                invalidate();
            });
        }
        if (!mAnimator.isStarted()) mAnimator.start();
        invalidate();
    }

    /** 淡出，动画结束后隐藏 */
    public void hideNow() {
        if (mAnimator != null) mAnimator.cancel();
        // 收起时清空状态，下一次录音不会残留上一轮的数字与消息
        mCount = "";
        mHolding = false;
        mMessage = null;
        mError = false;
        if (getVisibility() != VISIBLE) return;
        animate().cancel();
        animate().alpha(0f).setDuration(150).withEndAction(() -> setVisibility(GONE)).start();
    }

    /**
     * 录音实时状态（主线程调用）。
     *
     * @param holding  是否正按住语音键（长按）；点击式抬手后为 false
     * @param started  是否已经检测到说话（没开口前不计静音，不显示数字）
     * @param remainMs 静音倒计时剩余毫秒；&lt;0 表示不判停
     */
    public void setStatus(boolean holding, boolean started, int remainMs) {
        if (mMessage != null) return;   // 消息优先，别被录音状态冲掉
        String count = (started && remainMs >= 0)
                ? String.valueOf((remainMs + 99) / 100)   // 1500ms → 15
                : "";
        if (count.equals(mCount) && holding == mHolding) return;
        mCount = count;
        mHolding = holding;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int h = Math.round(HEIGHT_DP * mDensity);
        int w;
        if (mMessage != null) {
            float textW = mMsgPaint.measureText(mMessage);
            w = Math.round(PAD_L_DP * mDensity + ICON_R_DP * 2 * mDensity
                    + ICON_GAP_DP * mDensity + textW + PAD_R_DP * mDensity);
            int maxW = Math.round(getResources().getDisplayMetrics().widthPixels * 0.86f);
            if (w > maxW) w = maxW;
            int minW = Math.round(MSG_MIN_W_DP * mDensity);
            if (w < minW) w = minW;
        } else {
            w = Math.round(NORMAL_W_DP * mDensity);
        }
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec));
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mAnimator != null) {
            mAnimator.cancel();
            mAnimator = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        // 整体缓慢浮动 ±3dp，配合声波起伏，视觉上"飘"在键盘上方
        float floatY = (float) Math.sin(mPhase * Math.PI * 2) * 3f * mDensity;
        canvas.save();
        canvas.translate(0f, floatY);

        mRect.set(0f, 0f, w, h);
        float radius = h / 2f;
        canvas.drawRoundRect(mRect, radius, radius, mBgPaint);
        canvas.drawRoundRect(mRect, radius, radius, mBorderPaint);

        if (mMessage != null) {
            drawMessage(canvas, w, h);
        } else {
            drawBars(canvas, w, h);
            drawCount(canvas, w, h);
        }

        canvas.restore();
    }

    /** 消息态：左侧圆标 + 一行文字 */
    private void drawMessage(Canvas canvas, float w, float h) {
        float cy = h / 2f;
        float cx = PAD_L_DP * mDensity + ICON_R_DP * mDensity;

        // 圆标：错误用红底，普通（取消等）用灰底；中间画 ! 或 i
        mIconPaint.setStyle(Paint.Style.FILL);
        mIconPaint.setColor(mError ? 0xFFE05A4E : 0xFF7E8794);
        canvas.drawCircle(cx, cy, ICON_R_DP * mDensity, mIconPaint);

        mMarkPaint.setColor(0xFFFFFFFF);
        Paint.FontMetrics mf = mMarkPaint.getFontMetrics();
        float baseY = cy - (mf.ascent + mf.descent) / 2f;
        canvas.drawText(mError ? "!" : "i", cx, baseY, mMarkPaint);

        // 文字：可用宽度受限时逐字截断
        float left = cx + ICON_R_DP * mDensity + ICON_GAP_DP * mDensity;
        float avail = w - left - PAD_R_DP * mDensity;
        String txt = mMessage;
        if (mMsgPaint.measureText(txt) > avail) {
            while (txt.length() > 1 && mMsgPaint.measureText(txt + "…") > avail) {
                txt = txt.substring(0, txt.length() - 1);
            }
            txt = txt + "…";
        }
        Paint.FontMetrics fm = mMsgPaint.getFontMetrics();
        canvas.drawText(txt, left, cy - (fm.ascent + fm.descent) / 2f, mMsgPaint);
    }

    /** 普通态：声波条 */
    private void drawBars(Canvas canvas, float w, float h) {
        // 右侧固定预留"2 位数字 + 间距 + 按住图标"的宽度，条组按剩余空间居中；
        // 这样数字出现/消失、位数变化时条的位置都不跳。
        float reserve = 16f * mDensity + 8f * mDensity + 17f * mDensity + 10f * mDensity;
        float cx = Math.max(BAR_AREA_DP * mDensity / 2f, (w - reserve) / 2f);
        float cy = h / 2f;
        float gap = 7f * mDensity;
        float total = (BAR_COUNT - 1) * gap;
        mBarPaint.setStrokeWidth(4.5f * mDensity);
        float maxBar = h * 0.46f;
        float minBar = 3f * mDensity;

        for (int i = 0; i < BAR_COUNT; i++) {
            // 每根条错开相位，形成从左到右流动的波浪
            float t = (mPhase + i * 0.14f) % 1f;
            float level = 0.25f + 0.75f * (float) Math.abs(Math.sin(t * Math.PI * 2));
            float barH = minBar + (maxBar - minBar) * level;
            float x = cx - total / 2f + i * gap;
            canvas.drawLine(x, cy - barH / 2f, x, cy + barH / 2f, mBarPaint);
        }
    }

    /** 普通态：右侧倒计时数字 + 按住图标 */
    private void drawCount(Canvas canvas, float w, float h) {
        float cy = h / 2f;
        float textRight = w - (mHolding ? 30f * mDensity : 12f * mDensity);
        if (mCount.length() > 0) {
            Paint.FontMetrics fm = mTextPaint.getFontMetrics();
            float baseY = cy - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(mCount, textRight, baseY, mTextPaint);
        }

        // ---- 最右：按住语音键时的"按下"图标（方框 + 内部实心点）----
        if (mHolding) {
            float icx = w - 16f * mDensity;
            float halfW = 5.5f * mDensity;
            float halfH = 6f * mDensity;
            mIconPaint.setColor(0xFFFFFFFF);
            mIconPaint.setStyle(Paint.Style.STROKE);
            mIconPaint.setStrokeWidth(1.5f * mDensity);
            canvas.drawRoundRect(icx - halfW, cy - halfH, icx + halfW, cy + halfH,
                    2f * mDensity, 2f * mDensity, mIconPaint);
            mIconPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(icx, cy + 1.6f * mDensity, 2.4f * mDensity, mIconPaint);
        }
    }
}
