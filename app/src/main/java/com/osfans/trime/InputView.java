/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.androlua.LuaUtil;
import com.osfans.trime.core.Rime;
import com.osfans.trime.editor.LuaPatchManager;
import com.osfans.trime.keyboard.AbsKeyboardView;
import com.osfans.trime.keyboard.FlexboxKeyboardView;
import com.osfans.trime.keyboard.KeyboardView;
import com.osfans.trime.keyboard.ModifierState;
import com.osfans.trime.keyboard.RowKeyboardView;
import com.osfans.trime.keyboard.SymbolsKeyboardView;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import androidx.annotation.NonNull;

import org.luaj.Globals;
import org.luaj.LuaValue;
import org.luaj.lib.ResourceFinder;
import org.luaj.lib.jse.JsePlatform;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

public class InputView extends FrameLayout implements ResourceFinder {

    private View mKeyboardView;
    private Globals globals;
    private View oldView;
    private boolean mNormalAsciiMode;
    private String mKeyboardContext;
    private String mCurrentKeyboardVersion;
    private boolean mInputFieldKeyboard;
    private String mDefaultKeyboardId;
    private final Map<String, String> mViewVersions = new HashMap<>();

    public InputView(@NonNull Context context) {
        this(context, currentSchema(context));
    }

    public InputView(@NonNull Context context, String request) {
        this(context, request, null);
    }

    public InputView(@NonNull Context context, String request, Boolean normalAsciiMode) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);
        mNormalAsciiMode = normalAsciiMode == null ? Rime.getRimeOption("ascii_mode") : normalAsciiMode;
        setKeyboard(request);
    }

    private static String currentSchema(Context context) {
        String id = Rime.getCurrentRimeSchema();
        return com.osfans.trime.theme.SchemaKeyboardConfig.validId(id) ? id
                : Function.getPref(context).getString("select_schema_id", "");
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        try {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void setKeyboardView(KeyboardView keyboardView) {
        if (mKeyboardView instanceof KeyboardView && !((KeyboardView) mKeyboardView).isAsciiModeLocked())
            mNormalAsciiMode = Rime.getRimeOption("ascii_mode");
        if (keyboardView.isLock() && !mInputFieldKeyboard) {
            mViewCache.put(".default", keyboardView);
            // 原来这里无条件把「显示过的 lock=true 键盘」记成 mDefaultKeyboardId。
            // 而 getKeyboardId(".default") 又会拿它兜底，于是：
            //   用户手动锁定了 A（lock=true）→ A 被记成「默认」
            //   → 点「返回默认」解析出来还是 A → 永远回不到真正的默认键盘。
            // 29 号引入临时锁定后这条路径被频繁走到，症状就暴露了。
            // 现在只在「它本来就是方案默认」时才记，临时锁定不再污染默认值。
            String schemaId = currentSchema(getContext());
            String schemaDefault = ThemeManager.getKeyboard(schemaId);
            for (Map.Entry<String, KeyboardView> entry : mViewCache.entrySet()) {
                if (entry.getValue() != keyboardView) continue;
                if (!com.osfans.trime.theme.SchemaKeyboardConfig.validId(entry.getKey())) continue;
                if (entry.getKey().equals(schemaDefault)) mDefaultKeyboardId = entry.getKey();
                break;
            }
        }
        keyboardView.setAsciiMode(mNormalAsciiMode);
        Rime.setRimeOption("ascii_mode", keyboardView.isAsciiMode());
        setShifted(false);
        ModifierState.setShifted(false);
        ModifierState.setShiftLock(false);
        displayKeyboardView(keyboardView);
    }

    private void setKeyboardView(View keyboardView) {
        if (keyboardView instanceof KeyboardView) { setKeyboardView((KeyboardView) keyboardView); return; }
        displayKeyboardView(keyboardView);
    }

    private void displayKeyboardView(View keyboardView) {
        if (keyboardView == mKeyboardView) return;
        oldView = mKeyboardView;
        final View outgoing = oldView;
        mKeyboardView = keyboardView;
        keyboardView.animate().cancel(); keyboardView.setAlpha(1f);
        ViewParent parent = keyboardView.getParent();
        if (parent != null && parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(keyboardView);
        }
        addView(keyboardView, 0, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (outgoing != null) {
            // 旧键盘淡出
            outgoing.animate()
                    .alpha(0f)
                    .setDuration(100)
                    .withLayer() // 动画期间使用硬件层加速
                    .withEndAction(() -> {
                        if (outgoing != mKeyboardView) removeView(outgoing);
                        outgoing.setAlpha(1.0f);
                    })
                    .start();
        }
    }

    private String mCurrentSchemaId;

    // 2. 视图缓存：SchemaId -> KeyboardView 实例
    private final Map<String, KeyboardView> mViewCache = new HashMap<>();
    private final Map<String, SymbolsKeyboardView> mSymbolsViewCache = new HashMap<>();
    private final Map<String, View> mCustomViewCache = new HashMap<>();

    // ===== 主题工作室数据桥接：当前「实际显示键盘」的 Globals 静态快照 =====
    // 同进程的 tools Lua（主题工作室）通过 ThemeDataBridge.snapshot() 读它，拿到真实键盘布局，
    // 避免在工具沙箱里重跑键盘脚本（那会在 Luaj JNI 边界上把进程带走）。
    // 快照与「现在屏幕上显示的是哪个键盘」绑定，而不是与「本轮是否重跑了脚本」绑定：
    // 普通切换 / 缓存命中 / .reload 重建 / 自定义 View 键盘 / key_maps 符号键盘，全部同步。
    private static Globals sCurrentKeyboardGlobals;

    /** 主题工作室数据桥接：返回当前显示键盘的 Globals（可能为空） */
    public static Globals getCurrentKeyboardGlobals() {
        return sCurrentKeyboardGlobals;
    }

    // 与视图缓存并行的 Globals 缓存：缓存命中时没有新环境，得靠它把快照还原成该键盘的。
    // 键与 mViewCache / mCustomViewCache / mSymbolsViewCache 一致（一律用解析后的 id）。
    private final Map<String, Globals> mKeyboardGlobalsCache = new HashMap<>();

    /**
     * 主题工作室数据桥接：把「当前实际显示键盘」的 Globals 同步到静态快照。
     * freshGlobals 为本次新建的环境（缓存未命中时传入）；为 null 时按 id 从并行缓存取。
     * 不过滤键盘类型：rows / flex_box / keys / key_maps 都同步，工作室侧自行适配展示方式。
     */
    private void syncCurrentKeyboardGlobals(String id, Globals freshGlobals) {
        Globals g = freshGlobals != null ? freshGlobals : mKeyboardGlobalsCache.get(id);
        if (g == null) return;
        sCurrentKeyboardGlobals = g;
    }

    /**
     * 键盘切换来源。
     *
     * <p>上游的 {@code lock = true} 只用来记 {@code mDefaultKeyboardId}：当方案没有指定
     * 键盘（{@link #getKeyboardId} 里 {@code Config.getKeyboard(schemaId).isEmpty()}）时，
     * 用它当「本方案默认键盘」兜底。它是**方案的**默认值，不是**用户这次**的选择——
     * 换一个输入框、键盘收起重开，{@code onStartInput} 会重新按方案解析，用户手动
     * 点开的键盘就没了。所以「临时锁定」必须由切换来源来判断，不能靠 lock 自己。
     */
    public static final int KBD_MANUAL = 0;   // 用户主动切换 → 记锁定
    public static final int KBD_AUTO = 1;     // 按方案自动解析 → 锁定生效
    public static final int KBD_FORCED = 2;   // 按输入框类型强制（数字/密码等）→ 忽略锁定

    /**
     * 用户手动选中、且自身 {@code lock = true} 的键盘。跨输入框、隐藏再显示都保持，
     * 直到用户再手动换一个（lock=false 的就解除）或点「自动匹配」。
     *
     * <p>静态字段：{@code setTheme} 会重建 InputView，锁定状态必须跨实例保持。
     */
    private static String sLockedKeyboard;

    public void setKeyboard(String id) {
        setKeyboard(id, KBD_AUTO);
    }

    public void setKeyboard(String id, int mode) {
        if (id == null) return;
        mInputFieldKeyboard = ".input.number".equals(id) || ".input.ascii".equals(id);
        String context = Config.getTheme() + "\n" + Config.getKeyboardState() + "\n" + currentSchema(getContext());
        if (!context.equals(mKeyboardContext)) {
            mKeyboardContext = context; mCurrentSchemaId = null; mDefaultKeyboardId = null; oldView = null;
            mViewCache.clear(); mSymbolsViewCache.clear(); mCustomViewCache.clear(); mViewVersions.clear();
            // 主题工作室数据桥接：Globals 并行缓存与视图缓存同生共死，否则会留住上一套主题的对象
            mKeyboardGlobalsCache.clear();
            // 换主题/方案组/输入方案：旧键盘的锁定不再有意义——它可能属于上一套主题。
            sLockedKeyboard = null;
        }
        // 用户显式要求「回到默认」：先解锁再看，否则锁定会把这次请求顶掉。
        // Keyboard_default 键（select=".default"）和方案名都算这个意图，
        // 它们在 getKeyboardId 里都会解析成「方案默认键盘」。
        final boolean wantsDefault = ".default".equals(id) || isSchemaRequest(id);
        if (mode == KBD_MANUAL && wantsDefault) sLockedKeyboard = null;
        // 强制类型（数字/电话/密码/邮箱）永远按输入框走，否则锁在字母键盘上进密码框没法输。
        if (mode == KBD_AUTO && !TextUtils.isEmpty(sLockedKeyboard)) {
            if (keyboardFile(sLockedKeyboard).isFile()) id = sLockedKeyboard;
            else sLockedKeyboard = null;   // 键盘文件被删了，解锁
        }
        if (".last".equals(id)) {
            if (oldView != null) {
                setKeyboardView(oldView);
                mCurrentSchemaId = null;
            }
            return;
        }
        final boolean manual = (mode == KBD_MANUAL);
        id = getKeyboardId(id);
        String version = keyboardVersion(id);
        if (id.equals(mCurrentSchemaId) && version.equals(mCurrentKeyboardVersion)) {
            // 用户点了「已经显示着的」那个键盘：视图不变，但要按它的 lock 决定锁不锁。
            // lock=false 的键盘（符号、手写、数字）点一次不该变成全局锁定。
            //
            // 例外：用户这次是明确要「回到默认」，而解析出来的 id 恰好就是已显示的
            // 那个锁定键盘（方案默认值和锁定值重合时会这样）。此时不能再锁回去，
            // 否则刚才清的锁定被这一行又写回来，「返回默认」等于没生效。
            if (manual && !wantsDefault) sLockedKeyboard = isKeyboardLocked(id) ? id : null;
            return;
        }
        mCurrentSchemaId = id; mCurrentKeyboardVersion = version;
        if (!".default".equals(id) && !version.equals(mViewVersions.get(id))) {
            mViewCache.remove(id); mSymbolsViewCache.remove(id); mCustomViewCache.remove(id);
            // 主题工作室数据桥接：键盘文件变了，旧 Globals 也要丢，让脚本重跑后重新写入快照
            mKeyboardGlobalsCache.remove(id);
        }
        Log.w("TAG", "setKeyboard:e " + id);
        // 获取或创建 KeyboardView
        View customView = mCustomViewCache.get(id);
        if (customView != null) {
            // 主题工作室数据桥接：自定义 View 键盘走缓存命中，出口在 setKeyboardView 之后统一同步
            syncCurrentKeyboardGlobals(id, null);
            // 自定义 View 键盘同样是提前 return，出口到不了，就地按 lock 记锁定。
            if (manual && !wantsDefault) sLockedKeyboard = isKeyboardLocked(id) ? id : null;
            setKeyboardView(customView);
            return;
        }
        KeyboardView targetView = mViewCache.get(id);
        if (targetView == null) {
            // 初始化 Lua 环境
            Globals globals = JsePlatform.standardGlobals();
            globals.finder = this;
            String path = keyboardResourceName(id);
            File base = keyboardFile(id);
            try {
                LuaValue func = globals.loadfilex(base.isFile() ? base.getAbsolutePath() : path);
                if (func.isfunction()) {
                    LuaValue ret = func.call();
                    try { LuaPatchManager.applyFile(globals, globals, base); }
                    catch (Exception e) { ThemeManager.sendMsg("键盘补丁: " + e); }
                    if (ret.isuserdata(View.class)) {
                        customView = ret.touserdata(View.class);
                        mCustomViewCache.put(id, customView);
                        mViewVersions.put(id, version);
                        // 主题工作室数据桥接：自定义 View 键盘也是一种键盘，
                        // 先把它的 Globals 存进并行缓存再同步快照（缓存命中分支靠它还原）。
                        mKeyboardGlobalsCache.put(id, globals);
                        syncCurrentKeyboardGlobals(id, globals);
                        // 新建的自定义 View 键盘也在这里 return，补记锁定。
                        // 此时 header 已在并行缓存里，isKeyboardLocked 能读到 lock。
                        if (manual && !wantsDefault) sLockedKeyboard = isKeyboardLocked(id) ? id : null;
                        setKeyboardView(customView);
                        return;
                    }
                } else {
                    ThemeManager.sendMsg("setKeyboard " + func.tojstring());
                }
            } catch (Exception e) {
                ThemeManager.sendMsg("setKeyboard " + e);
            }
            //Log.w("TAG", "setKeyboard: "+globals.checktable().dump().tojstring() );
            // 创建并存入缓存
            if (globals.get("rows").istable()) {
                targetView = new RowKeyboardView(getContext(), globals);
            } else if (globals.get("flex_box").istable()) {
                targetView = new FlexboxKeyboardView(getContext(), globals);
            } else if (globals.get("keys").istable()) {
                targetView = new AbsKeyboardView(getContext(), globals);
            } else if (globals.get("key_maps").istable()) {
                SymbolsKeyboardView symbolsView = mSymbolsViewCache.get(id);
                if (symbolsView == null) {
                    symbolsView = new SymbolsKeyboardView(getContext(), globals);
                    mSymbolsViewCache.put(id, symbolsView);
                }
                mViewVersions.put(id, version);
                // 主题工作室数据桥接：符号键盘在这里提前 return，出口走不到，
                // 必须就地存缓存 + 同步快照，否则工具里看到的是上一个键盘的布局。
                mKeyboardGlobalsCache.put(id, globals);
                syncCurrentKeyboardGlobals(id, globals);
                // 符号键盘走 showCustomView，出口到不了 setKeyboardView，就地记锁定。
                if (manual && !wantsDefault) sLockedKeyboard = isKeyboardLocked(id) ? id : null;
                if (TrimeService.getInstance() != null) TrimeService.getInstance().showCustomView(symbolsView);
                mCurrentSchemaId = null;
                return;
            } else {
                globals = JsePlatform.standardGlobals(); globals.finder = this;
                LuaValue func = globals.loadfilex("themes/default/keyboards/qwerty36.lua");
                if (func.isfunction())
                    func.call();
                targetView = new RowKeyboardView(getContext(), globals);
            }
            // 主题工作室数据桥接：本轮脚本环境入库，真正写快照放到出口统一做。
            // 注意放在后面这个兜底分支之后 —— 那里会重新赋值 globals（qwerty36 兜底），
            // 要存的必须是「最终真的用来建视图的那个环境」。
            mKeyboardGlobalsCache.put(id, globals);
            mViewCache.put(id, targetView);
            mViewVersions.put(id, version);
        }
        setKeyboardView(targetView);
        // 主题工作室数据桥接：唯一出口按「最终要显示的键盘」统一同步快照。
        // 缓存命中时 globals 从并行缓存取；缓存未命中时是本轮新建环境。
        syncCurrentKeyboardGlobals(id, null);
        // 锁定与否只看键盘自己的 lock：lock=true 才跨输入框/收起保持，
        // lock=false 的手动切换只对这一次生效，回到默认交给下一个 onStartInput。
        if (manual && !wantsDefault) sLockedKeyboard = targetView.isLock() ? id : null;
    }

    /** 请求的是不是「本方案的默认键盘」（方案名 / 空 / 手写 .default）。 */
    private boolean isSchemaRequest(String id) {
        if (id == null) return true;
        String schemaId = currentSchema(getContext());
        return id.isEmpty() || id.equals(schemaId)
            || normalizeKeyboardId(id).equals(schemaId);
    }

    /**
     * 键盘 Lua 里的 {@code lock}：true 表示这是该方案的常驻键盘。
     *
     * <p>符号键盘 / 自定义 View 键盘没有 KeyboardView 实例，读不到 isLock()，
     * 这时退回 View 缓存里那个环境快照——12 号的 mKeyboardGlobalsCache 已经存了它。
     */
    private boolean isKeyboardLocked(String id) {
        KeyboardView view = mViewCache.get(id);
        if (view != null) return view.isLock();
        Globals globals = mKeyboardGlobalsCache.get(id);
        return globals != null && globals.get("lock").toboolean();
    }

    /** 解除临时锁定，回到「按方案自动解析」。仅供「自动匹配」等显式动作调用。 */
    public static void clearLockedKeyboard() {
        sLockedKeyboard = null;
    }

    /** 当前锁定的键盘 id；没有锁定时为空串。供设置界面回显状态。 */
    public static String getLockedKeyboard() {
        return sLockedKeyboard == null ? "" : sLockedKeyboard;
    }

    private String getKeyboardId(String id) {
        String schemaId = currentSchema(getContext());
        boolean fieldKeyboard = ".input.number".equals(id) || ".input.ascii".equals(id);
        if (fieldKeyboard) id = id.substring(7);
        id = normalizeKeyboardId(id);
        if (!fieldKeyboard && (id.isEmpty() || ".default".equals(id) || id.equals(schemaId))) {
            if (".default".equals(id) && mDefaultKeyboardId != null && Config.getKeyboard(schemaId).isEmpty()) {
                try {
                    if (com.osfans.trime.theme.SchemaKeyboardConfig.read(new File(Config.getThemeDir(Config.getTheme())))
                            .resolve(schemaId, Config.getKeyboardState()) == null) return mDefaultKeyboardId;
                } catch (java.io.IOException ignored) {}
            }
            return ThemeManager.getKeyboard(schemaId);
        }
        // Resolve the local file before validating the identifier. This keeps
        // custom Lua View keyboards working when they use a path-like ID.
        if (keyboardFile(id).isFile()) return id;
        if (!com.osfans.trime.theme.SchemaKeyboardConfig.validId(id)) return ThemeManager.getKeyboard(schemaId);
        try (InputStream ignored = getContext().getAssets().open("themes/default/keyboards/" + keyboardResourceName(id))) { return id; }
        catch (java.io.IOException ignored) { return ThemeManager.getKeyboard(schemaId); }
    }

    private String keyboardVersion(String id) {
        if (".default".equals(id)) return ".default";
        File file = keyboardFile(id), patch = LuaPatchManager.file(file);
        return file.isFile() + ":" + file.lastModified() + ":" + file.length() + ":" + patch.lastModified() + ":" + patch.length();
    }

    private static String normalizeKeyboardId(String id) {
        if (id == null) return "";
        return id.endsWith(".lua") ? id.substring(0, id.length() - 4) : id;
    }

    private static String keyboardResourceName(String id) {
        return id != null && id.endsWith(".lua") ? id : id + ".lua";
    }

    private File keyboardFile(String id) {
        String name = keyboardResourceName(id);
        File direct = new File(name);
        if (direct.isFile()) return direct;
        return new File(findFile(name));
    }

    @Override
    public InputStream findResource(String name) {
        if (TextUtils.isEmpty(name))
            return null;
        try {
            if (new File(name).exists())
                return new FileInputStream(name);
        } catch (Exception e) {
            if (BuildConfig.DEBUG)
                e.printStackTrace();
        }
        try {
            return new FileInputStream(new File(Config.getKeyboardDir(), name));
        } catch (Exception e) {
            if (BuildConfig.DEBUG)
                e.printStackTrace();
        }
        if (!name.endsWith(".lua"))
            return null;
        try {
            return getContext().getAssets().open("themes/default/keyboards/" + name);
        } catch (Exception e) {
            if (BuildConfig.DEBUG)
                e.printStackTrace();
        }
        try {
            //name = name.replace(".lua", "");
            //if (!name.startsWith("themes/default/") && !TextUtils.isEmpty(name)) {
            //    //Toast.makeText(getContext(), "未找到 " + name, Toast.LENGTH_SHORT).show();
            //    return null;
            //}
            return getContext().getAssets().open(name);
        } catch (Exception e) {
            if (BuildConfig.DEBUG)
                e.printStackTrace();
        }
        return null;
    }

    @Override
    public String findFile(String filename) {
        if (TextUtils.isEmpty(filename))
            return null;
        if (filename.startsWith("/"))
            return filename;
        return new File(Config.getKeyboardDir(), filename).getAbsolutePath();
    }

    public void invalidateComposingKeys() {
        if (mKeyboardView instanceof KeyboardView)
            ((KeyboardView) mKeyboardView).invalidateComposingKeys();
    }

    public void invalidateAllKeys() {
        if (mKeyboardView instanceof KeyboardView)
            ((KeyboardView) mKeyboardView).invalidateAllKeys();
        //for (KeyboardView value : mViewCache.values()) {
        //    value.invalidateAllKeys();
        //}
    }

    public boolean isShifted() {
        return ModifierState.isShifted();
    }

    public void setShifted(boolean shifted) {
        if (mKeyboardView instanceof KeyboardView)
            ((KeyboardView) mKeyboardView).setShifted(shifted);
    }

    public void setAsciiMode(boolean asciiMode) {
        if (mKeyboardView instanceof KeyboardView) {
            if (!((KeyboardView) mKeyboardView).isAsciiModeLocked()) mNormalAsciiMode = asciiMode;
            ((KeyboardView) mKeyboardView).setAsciiMode(asciiMode);
        }
    }

    public boolean getNormalAsciiMode() {
        return mKeyboardView instanceof KeyboardView && !((KeyboardView) mKeyboardView).isAsciiModeLocked()
                ? Rime.getRimeOption("ascii_mode") : mNormalAsciiMode;
    }

    public View getKeyboardView() {
        return mKeyboardView;
    }
}
