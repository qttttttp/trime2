package com.osfans.trime.keyboard;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ImageSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.osfans.trime.Config;
import com.osfans.trime.Key;
import com.osfans.trime.Event;
import com.osfans.trime.TrimeService;
import com.osfans.trime.core.MenuSnapshot;
import com.osfans.trime.core.Rime;
import com.osfans.trime.core.SchemaItem;
import com.osfans.trime.dialog.MenuAppearanceChoices;
import com.osfans.trime.dialog.MenuGroupChoices;
import com.osfans.trime.dialog.MenuResourceChoices;
import com.androlua.LuaActivity;
import android.net.Uri;
import com.osfans.trime.editor.EditorActivity;
import com.osfans.trime.theme.KeyStyle;
import com.osfans.trime.theme.Style;
import com.osfans.trime.theme.ThemeManager;
import com.osfans.trime.util.Function;

import org.luaj.LuaTable;
import org.luaj.LuaValue;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Native key-area menu and its selection pages. */
public final class MenuKeyboardView extends LinearLayout {
    private final TrimeService service;
    private final Runnable close;
    private final Style style;
    private final MenuPanelUi panelUi;
    private final LinearLayout header,body;
    private final ScrollView scroll;
    private final java.util.Set<String> menuOptions;
    private enum Page { MENU,SWITCHES,EFFECTS,GROUPS,SCHEMES,THEMES,STYLES,SCRIPTS,TOOLS,PRESETS }
    private Page page=Page.MENU;
    private MenuAppearanceChoices appearance;
    private MenuGroupChoices groups;
    private MenuResourceChoices resources;
    /**
     * 长按进入 PRESETS 页时，正在改的是哪个按钮 —— 也是偏好键名的后缀。
     *
     * 老四按钮（剪贴板/短语/符号/脚本）沿用原来的 slot 名，
     * 这样已经存进偏好的绑定不会因为扩展而失效；
     * 其它键用 targetId() 生成的稳定标识。
     */
    private String presetTarget=null;
    /** 长按设置页标题里显示的这个键的名字。 */
    private String presetTitle="";
    /** presetOptionText 的回退顺序：option 是正主，其余是没 option 时的替代显示。 */
    private static final String[] PRESET_OPTION_FIELDS={"option","select","toggle","text","commit","description"};
    private String appearanceKey="",themeName="",styleName="";
    private boolean disposed;
    private String fingerprint="";
    private final Runnable refreshTask=()->{if(!disposed&&isAttachedToWindow())refresh();};

    public MenuKeyboardView(Context context,TrimeService service,Runnable close){
        super(context);this.service=service;this.close=close;
        setOrientation(VERTICAL);setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        MenuPanelUi.allowShadows(this);
        setContentDescription("输入法菜单");
        style=new Style(MenuStyle.resolve(ThemeManager.getStyle().getTable()));
        menuOptions=MenuKeyState.toggles(style.get("keys"),Key.presetKeys);
        menuOptions.addAll(Arrays.asList(MenuStyle.effectToggleNames()));
        panelUi=new MenuPanelUi(context,style.getTable(),new MenuPanelUi.Media(){
            public void icon(TextView target,String name,int color,int pixels){LuaTable table=new LuaTable();table.set("text_color",color);table.set("text_size",pixels/getResources().getDisplayMetrics().density);CharSequence span=new KeyStyle(table).getSpan(name);if(span instanceof Spanned)target.setText(span);}
            public void background(View target,String name){File file=Config.findStyleMedia(name,"images");if(file!=null)target.setBackground(new com.androlua.LuaBitmapDrawable(file.getAbsolutePath()));}
            public void font(TextView target,LuaValue face){target.setTypeface(face.istable()?new KeyStyle(face).getFont():android.graphics.Typeface.DEFAULT);}
        });
        setBackground(ThemeManager.getStyle().getBoolean("shared_background",false)?null:style.getBackground(0xffdddddd));
        LiquidGlassFrameLayout.configureBackdrop(this,style);
        int padding=dimension(style,"padding",10,0,40);setPadding(padding,0,padding,padding);
        header=new LinearLayout(context);header.setGravity(Gravity.CENTER_VERTICAL);
        MenuPanelUi.allowShadows(header);
        addView(header,new LayoutParams(-1,dimension(style.getStyle("title"),"height",40,36,80)));
        scroll=MenuPanelUi.scrollViewport(context);
        scroll.setVerticalScrollBarEnabled(false);addView(scroll,new LayoutParams(-1,0,1));
        body=new LinearLayout(context);body.setOrientation(VERTICAL);MenuPanelUi.allowShadows(body);scroll.addView(body,new ScrollView.LayoutParams(-1,-2));
        refresh();
    }
    private int dp(float value){return (int)(getResources().getDisplayMetrics().density*value+.5f);}
    private int dimension(Style s,String key,int fallback,int min,int max){return dp(Math.max(min,Math.min(max,s.getInt(key,fallback))));}
    private KeyStyle face(String name){return new KeyStyle(style.getStyle(name).getTable());}
    private TextView text(String value,KeyStyle face){
        TextView view=new TextView(getContext());view.setText(value);view.setTextColor(face.getTextColor());
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP,Math.max(8,Math.min(48,face.getTextSize())));
        view.setTextColor(new ColorStateList(new int[][]{new int[]{android.R.attr.state_pressed},new int[]{}},new int[]{face.getStyle("pressed").getColor("text_color",face.getTextColor()),face.getTextColor()}));
        view.setDuplicateParentStateEnabled(true);view.setTypeface(face.getFont());view.setGravity(Gravity.CENTER_VERTICAL);view.setIncludeFontPadding(false);
        return view;
    }
    private void clickable(View view,Style face,Runnable action){
        StateListDrawable states=new StateListDrawable();states.addState(new int[]{android.R.attr.state_pressed},face.getStyle("pressed",face).getBackground(face.getBackgroundColor(0)));
        states.addState(new int[]{},face.getBackground(0));view.setBackground(states);
        view.setElevation(face.getSize("elevation",0));
        if(android.os.Build.VERSION.SDK_INT>=28){view.setOutlineAmbientShadowColor(face.getColor("shadow_color",0));view.setOutlineSpotShadowColor(face.getColor("shadow_color",0));}
        view.setClickable(true);view.setFocusable(true);view.setOnClickListener(v->action.run());
    }
    private TextView action(String label,String name,Runnable run){
        TextView view=text(label,face(name));view.setDuplicateParentStateEnabled(false);view.setGravity(Gravity.CENTER);view.setPadding(dp(10),dp(4),dp(10),dp(4));view.setSingleLine(true);view.setEllipsize(TextUtils.TruncateAt.END);
        view.setMinHeight(dp(40));clickable(view,style.getStyle(name),run);return view;
    }
    private void heading(){
        String title=page==Page.PRESETS?"长按 · "+presetTitle:page==Page.SWITCHES?"方案开关":page==Page.EFFECTS?"键盘特效":page==Page.GROUPS?"选择方案组":page==Page.SCHEMES?"选择输入方案":page==Page.THEMES?"选择主题":page==Page.STYLES?"选择样式":page==Page.SCRIPTS?"脚本":page==Page.TOOLS?"工具":"菜单";
        header.removeAllViews();header.addView(panelUi.header(title,page!=Page.MENU,this::back,()->edit(true)),new LayoutParams(-1,-1));
    }
    private void showPage(Page target){page=target;fingerprint="";refresh();scroll.scrollTo(0,0);}
    public void showSchemes(){showPage(Page.SCHEMES);}
    private void showGroups(){groups=new MenuGroupChoices();showPage(Page.GROUPS);}
    private void showAppearance(boolean themes){appearance=new MenuAppearanceChoices(themes);showPage(themes?Page.THEMES:Page.STYLES);}
    private void showResources(boolean tools){resources=new MenuResourceChoices(tools);showPage(tools?Page.TOOLS:Page.SCRIPTS);}
    public void showEffects(){showPage(Page.EFFECTS);}
    public void back(){if(page!=Page.MENU){appearance=null;groups=null;resources=null;showPage(Page.MENU);}else close.run();}
    private boolean toggleEvent(Event event){
        return event.getCode()==KeyEvent.KEYCODE_SWITCH_CHARSET
                &&TextUtils.isEmpty(event.getCommit())&&TextUtils.isEmpty(event.getText());
    }
    private void activate(Event event){
        if(disposed)return;
        if(toggleEvent(event)){service.onEvent(event);requestRefresh();return;}
        if(TextUtils.isEmpty(event.getCommit())&&TextUtils.isEmpty(event.getText())&&TextUtils.isEmpty(event.getSelect())){
            if(event.getCode()==KeyEvent.KEYCODE_SETTINGS){
                if("theme".equals(event.getOption())){showAppearance(true);return;}
                if("color".equals(event.getOption())){showAppearance(false);return;}
                if("group".equals(event.getOption())){showGroups();return;}
                if("schema".equals(event.getOption())){showSchemes();return;}
                if("scripts".equals(event.getOption())){showResources(false);return;}
                if("tools".equals(event.getOption())){showResources(true);return;}
                if("keyboard_effects".equals(event.getOption())){showEffects();return;}
            }else if(event.getCode()==KeyEvent.KEYCODE_PROG_RED){showAppearance(false);return;}
        }
        close.run();service.onEvent(event);
    }
    public void dispose(){disposed=true;removeCallbacks(refreshTask);}
    public void requestRefresh(){if(disposed)return;removeCallbacks(refreshTask);postDelayed(refreshTask,24);}
    @Override protected void onDetachedFromWindow(){removeCallbacks(refreshTask);super.onDetachedFromWindow();}
    private void edit(boolean buttons){
        boolean effectsPage=page==Page.EFFECTS;
        File file=new File(Config.getStyleDir(Config.getStyle()),"main.lua");
        if(!file.isFile()){Toast.makeText(getContext(),"当前样式文件不存在，请在资源管理中选择样式",Toast.LENGTH_SHORT).show();return;}
        close.run();
        Intent intent=new Intent(getContext(),EditorActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(EditorActivity.MODE,1).putExtra(EditorActivity.EXTRA_FILE,file.getAbsolutePath())
                .putExtra(EditorActivity.EXTRA_PALETTE_GROUP,effectsPage?"keyboard_effects":"menu")
                .putExtra(EditorActivity.EXTRA_MANAGE_BUTTONS,buttons&&!effectsPage);
        getContext().startActivity(intent);
    }
    public void refresh(){
        if(disposed)return;
        Rime rime=service.getRime();MenuSnapshot snapshot=rime!=null&&rime.isReady()?rime.menuSnapshot(menuOptions):null;
        StringBuilder stamp=new StringBuilder(page.name());
        String selectedAppearance=Config.getKeyboardState().name()+"/"+Config.getTheme()+"/"+Config.getStyle();
        if(!selectedAppearance.equals(appearanceKey)){
            appearanceKey=selectedAppearance;themeName=MenuAppearanceChoices.currentName(true);styleName=MenuAppearanceChoices.currentName(false);
        }
        stamp.append('|').append(Config.getGroup()).append('|').append(selectedAppearance);
        // 长按设置页的「当前」标记取自偏好里的绑定值，绑定值变化不体现在上面任何一项里，
        // 不并进指纹的话，改完点回来会看到旧的勾选（refresh 被指纹提前 return 掉）。
        if(page==Page.PRESETS){
            stamp.append("|target=").append(presetTarget==null?"":presetTarget);
            stamp.append("|bind=").append(presetTarget==null?"":String.valueOf(Function.loadString(getContext(),buttonPref(presetTarget),"")));
        }
        if(snapshot!=null){stamp.append(snapshot.schemaId).append(snapshot.options);for(SchemaItem item:snapshot.schemes)stamp.append(item.getId()).append(item.getName());for(MenuSnapshot.Option opt:snapshot.switches)stamp.append(opt.index).append(opt.orderKey).append(opt.label).append(opt.nextLabel);}
        for(String toggle:KeyboardEffectConfig.toggleNames())stamp.append('|').append(toggle).append('=').append(Config.isKeyboardEffectEnabled(toggle));
        if(stamp.toString().equals(fingerprint))return;fingerprint=stamp.toString();
        heading();body.removeAllViews();refreshBody(rime,snapshot);MenuPanelUi.insetShadows(scroll,body);
    }
    private void refreshBody(Rime rime,MenuSnapshot snapshot){
        // 长按设置页：完全不依赖 rime/snapshot，纯读主题里的 preset_keys。
        if(page==Page.PRESETS){refreshPresets();return;}
        if(page==Page.SCRIPTS||page==Page.TOOLS){
            final MenuResourceChoices choices=resources;
            if(choices.items.isEmpty()){row(text(choices.tools?"暂无工具，请在工具文件夹中添加工具":"暂无脚本，请在脚本文件夹中添加脚本",face("schema")),dp(48));return;}
            for(MenuResourceChoices.Item item:choices.items){
                row(panelUi.resource(item.label,choices.tools?"工具":"脚本",item.icon,()->{
                    if(disposed||resources!=choices||page!=(choices.tools?Page.TOOLS:Page.SCRIPTS))return;
                    if(!choices.isCurrent(item)){
                        Toast.makeText(getContext(),"文件已变化，请重新选择",Toast.LENGTH_SHORT).show();showResources(choices.tools);return;
                    }
                    if(choices.tools){
                        Intent intent=new Intent(service,LuaActivity.class).setData(Uri.parse(item.file.getAbsolutePath()))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_NEW_DOCUMENT|Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                        try{service.startActivity(intent);close.run();}
                        catch(android.content.ActivityNotFoundException|SecurityException error){Toast.makeText(getContext(),"工具打开失败",Toast.LENGTH_SHORT).show();}
                    }else{
                        LuaTable action=new LuaTable();action.set("command",item.name);action.set("label",item.label);
                        close.run();service.onEvent(new Event(action));
                    }
                }),dimension(style.getStyle("schema"),"height",48,40,100));
            }return;
        }
        if(page==Page.GROUPS){
            if(groups.items.isEmpty()){row(text("暂无方案组，请先在资源管理中添加",face("schema")),dp(48));return;}
            for(MenuGroupChoices.Item item:groups.items)row(panelUi.choice(item.label,"方案组",item.selected,()->{
                if(disposed||page!=Page.GROUPS)return;
                if(groups.apply(item,service)){if(!disposed)back();}
                else{Toast.makeText(getContext(),"方案组已变化或引擎尚未就绪，请重新选择",Toast.LENGTH_SHORT).show();back();}
            }),dimension(style.getStyle("schema"),"height",48,40,100));
            return;
        }
        if(page==Page.THEMES||page==Page.STYLES){
            if(appearance.items.isEmpty()){row(text(appearance.themes?"暂无主题，请先导入或部署主题":"暂无样式，请先在资源管理中添加",face("schema")),dp(48));return;}
            for(MenuAppearanceChoices.Item item:appearance.items){
                row(panelUi.choice(item.label,appearance.themes?"主题":"样式",item.selected,()->{
                    if(disposed||page!=Page.THEMES&&page!=Page.STYLES)return;
                    if(appearance.apply(item)){if(!disposed)back();}
                    else{Toast.makeText(getContext(),"配置已变化，请重新选择",Toast.LENGTH_SHORT).show();back();}
                }),dimension(style.getStyle("schema"),"height",48,40,100));
            }return;
        }
        if(page==Page.SCHEMES){
            if(snapshot==null){row(text("输入引擎尚未就绪",face("key")),dp(48));return;}
            if(snapshot.schemes.isEmpty()){
                body.addView(action("暂无启用方案 · 前往管理","schema",()->{close.run();service.showSchemaDialog();}));return;
            }
            for(SchemaItem item:snapshot.schemes){
                final String group=Config.getGroup();
                View view=panelUi.schema(item.getName().trim().isEmpty()?item.getId():item.getName(),true,snapshot.schemaId.equals(item.getId()),()->{
                    if(disposed||page!=Page.SCHEMES||!group.equals(Config.getGroup()))return;
                    if(!item.getId().equals(snapshot.schemaId)&&!rime.selectSchema(item.getId())){Toast.makeText(getContext(),"方案切换失败",Toast.LENGTH_SHORT).show();return;}
                    Function.saveString(getContext(),"select_schema_id",item.getId());showPage(Page.MENU);
                });row(view,dimension(style.getStyle("schema"),"height",48,40,100));
            }return;
        }
        if (page == Page.SWITCHES) {
            menuTiles(rime, snapshot);
            return;
        }
        if (page == Page.EFFECTS) {
            List<View> tiles = new ArrayList<>();
            int index = 0;
            for (int i=0;i<KeyboardEffectConfig.NAMES.length;i++) {
                View tile = customTile(KeyboardEffectConfig.action(i), ++index, snapshot);
                if (tile != null) tiles.add(tile);
            }
            KeyStyle key=face("key");
            tiles.add(panelUi.tile("全部关闭","全部关闭","全部关闭",key.getTable(),"","",()->{
                for(String toggle:KeyboardEffectConfig.toggleNames())Config.setKeyboardEffectEnabled(toggle,false);
                service.refreshKeyboardEffects();
                requestRefresh();
            }));
            panelUi.grid(body, tiles);
            return;
        }
        LinearLayout entries=new LinearLayout(getContext());MenuPanelUi.allowShadows(entries);
        int gap=dimension(style,"spacing",4,0,32);
        String schemaName=snapshot==null?"加载中":snapshot.schemaName.isEmpty()?snapshot.schemaId:snapshot.schemaName;
        String[] labels={"方案组","输入方案","主题","样式"};
        String[] values={MenuGroupChoices.displayName(Config.getGroup()),schemaName,themeName,styleName};
        String[] icons={"group_icon","schema_icon","theme_icon","style_icon"};
        Runnable[] actions={this::showGroups,this::showSchemes,()->showAppearance(true),()->showAppearance(false)};
        for(int i=0;i<labels.length;i++){
            View entry=panelUi.entry(labels[i],values[i],style.getStyle("entry").getString(icons[i],labels[i]),actions[i]);
            LayoutParams lp=new LayoutParams(0,-1,1);if(i>0)lp.leftMargin=gap;entries.addView(entry,lp);
        }
        row(entries,dimension(style.getStyle("entry"),"height",64,64,140));
        LayoutParams divider=new LayoutParams(-1,dp(1));
        divider.bottomMargin=gap;
        body.addView(panelUi.divider(),divider);
        menuTiles(rime, snapshot);
    }

    private void menuTiles(Rime rime, MenuSnapshot snapshot) {
        boolean switchesOnly = page == Page.SWITCHES;
        if (snapshot == null || switchesOnly && snapshot.switches.isEmpty()) {
            row(text(snapshot == null ? "输入引擎尚未就绪" : "当前方案没有可显示的开关", face("key")), dp(40));
            if (switchesOnly) return;
        }
        List<MenuSnapshot.Option> options = snapshot == null ? Collections.emptyList() : snapshot.switches;
        MenuOrder order = new MenuOrder(style.get("keys"), MenuSnapshot.switchIds(options),
                switchesOnly || style.getBoolean("expand_schema_switches", true));
        List<View> tiles = new ArrayList<>();
        for (MenuOrder.Slot slot : order.items()) {
            if (slot.switchIndex >= 0) {
                MenuSnapshot.Option option = options.get(slot.switchIndex);
                tiles.add(panelUi.schemaSwitch(option.label, option.nextLabel, () -> {
                    if (disposed) return;
                    rime.toggleMenuSwitch(snapshot.schemaId, option.index);
                    refresh();
                }));
            } else if (slot.group) {
                tiles.add(panelUi.switchGroup(() -> showPage(Page.SWITCHES)));
            } else if (!switchesOnly && snapshot != null) {
                View tile = customTile(slot.entry, slot.sourceIndex, snapshot);
                if (tile != null) tiles.add(tile);
            }
        }
        panelUi.grid(body, tiles);
    }

    private View customTile(LuaValue entry, int index, MenuSnapshot snapshot) {
        Event event;
        try {
            LuaValue click = entry.istable() ? entry.get("click") : LuaValue.NIL;
            LuaValue action = click.isnil() ? entry : click;
            event = action.istable() ? new Event(action) : new Event(action.tojstring());
        } catch (Exception e) {
            return null;
        }
        String fallback = toggleEvent(event) ? "" : event.getLabel();
        if (fallback == null || fallback.isEmpty()) fallback = "按钮 " + index;
        MenuKeyState.Display display = MenuKeyState.resolve(entry, presetTable(), fallback,
                name -> Config.isKeyboardEffectToggle(name) ? Config.isKeyboardEffectEnabled(name)
                        : snapshot != null && snapshot.option(name));
        KeyStyle key = face("key");
        LuaValue named = entry.istable() ? entry.get("style") : LuaValue.NIL;
        if (named.type() == LuaValue.TSTRING) key = ThemeManager.getStyle().getKeyStyle(named.tojstring(), key);
        final String slot = buttonSlot(event, entry);
        // 每个键都要有稳定的身份：老四按钮用原 slot 名（存进偏好的绑定不能失效），
        // 其它键用 targetId() 拼的稳定标识（见该方法注释）。
        final String target = slot != null ? slot : targetId(event, entry, index);
        final LuaValue picked = buttonPick(target);
        // 改过点击行为后，按钮文字直接显示改后的 label，而不是「原标签 → 新标签」。
        String shown = picked.isnil() ? display.label : presetLabel(picked);
        if (shown.isEmpty()) shown = display.label;
        View tile = panelUi.tile(shown, display.icon, display.fallback, key.getTable(),
                display.current, display.next, () -> {
                    LuaValue chosen = buttonPick(target);
                    if (chosen.isnil()) activate(event); else runPreset(chosen);
                });
        // 所有键都挂长按，不再限于原来那四个按钮。
        //
        // 也不再按「这个键自己属于哪一类」去筛。菜单里的默认按钮大多是
        // send=Eisu_toggle + select=xxx 那一套，按它筛出来的池子对用户没用；
        // 真正想换的是「脚本、打开 App、切键盘、开设置、切状态」这五类，
        // 所以候选池是固定白名单（见 presetRunnable），长按哪个键都看到同一份列表。
        //
        // caption 必须在进 lambda 之前算好：lambda 里只能引用 effectively-final
        // 的变量，而 fallback 被重新赋过值、display 是每轮新建的局部变量。
        final String caption = display.label == null || display.label.isEmpty() ? fallback : display.label;
        tile.setOnLongClickListener(v -> {
            if (disposed) return true;
            showPresets(target, caption);
            return true;
        });
        return tile;
    }

    /**
     * 老四按钮的 slot 名（clipboard/phrase/symbols/scripts）。
     *
     * 长按已对所有键开放，这个方法只用来认出那四个老按钮，
     * 让它们继续用原来的偏好键名，已存的绑定不会失效。其它键一律走 targetId()。
     *
     * 判据分两步，第二步是「长按弹不出来」那个问题的关键：
     *
     * ① 先看 Event 自己解析出来的 select/option/code。
     * ② 解析不出来时，回到主题里那条原始配置再解析一次。
     *
     * 为什么需要 ②：菜单 keys 里的每一项都可能是字符串引用，
     * 例如 `menu.keys = { "Keyboard_clipboard" }`。这种写法要靠
     * Event(String) 去 Key.presetKeys 里查表才能拿到 select，
     * 而 19 号把 presetKeys 改成惰性填充之后，只要 setTheme() 没跑完
     * （或主题脚本先 bindClass(Key) 触发 clinit），它就是一张空表 ——
     * select 解析成空串，slot 为 null。
     *
     * ② 用 MenuKeyState.action() 从原始 entry 里取出真实的表，
     * 它是上游给菜单统一做「字符串引用 → 实际表」解析的地方，比按 label 反查可靠。
     */
    private String buttonSlot(Event event,LuaValue entry){
        String slot=buttonSlotOf(event.getSelect(),event.getOption(),event.getCode());
        if(slot!=null)return slot;
        LuaValue action=MenuKeyState.action(entry,presetTable());
        if(!action.istable())return null;
        return buttonSlotOf(action.get("select").optjstring(""),action.get("option").optjstring(""),
                new Event(action).getCode());
    }
    /** 由 select / option / code 三元组判定 slot，两处调用共用同一套规则。 */
    private String buttonSlotOf(String select,String option,int code){
        if("clipboard".equals(select))return "clipboard";
        if("phrase".equals(select))return "phrase";
        if("symbols".equals(select)||"symbols_ext".equals(select))return "symbols";
        if(code==KeyEvent.KEYCODE_SETTINGS&&"scripts".equals(option))return "scripts";
        return null;
    }
    /**
     * 非老四按钮的稳定身份。
     *
     * 不能直接用下标当身份：菜单 keys 可以被主题改顺序、增删，下标一变，
     * 之前存的绑定就跑到别的键身上去了。也不能用 label：它可以被本地化或主题覆盖。
     *
     * 所以按优先级取「这条配置自己写出来的内容」做指纹：
     *   ① send + select + option + command + text（最能区分的一条）
     *   ② 退到 label
     *   ③ 再退到下标（只在什么都没写的时候发生）
     * 内容一样的两条配置本来就是同一个行为，绑在一起不会错。
     */
    private String targetId(Event event,LuaValue entry,int index){
        LuaValue action=MenuKeyState.action(entry,presetTable());
        String send="",select="",option="",command="",text="";
        if(action.istable()){
            send=action.get("send").optjstring("");
            select=action.get("select").optjstring("");
            option=action.get("option").optjstring("");
            command=action.get("command").optjstring("");
            text=action.get("text").optjstring("");
        }
        String body=send+"|"+select+"|"+option+"|"+command+"|"+text;
        if(body.replace("|","").trim().isEmpty())body=event.getLabel();
        if(body==null||body.trim().isEmpty())body="#"+index;
        return "k"+Integer.toHexString(body.hashCode());
    }
    private String buttonPref(String target){return "menu_button_script_"+target;}
    /**
     * 读回该按钮绑定的 preset_keys 项；没绑定返回 LuaValue.NIL。
     *
     * 偏好里存的是 preset_keys 的键名（如 LunarDate），不是文件名。
     * 这样重置原型即恢复默认，且和主题里 override 的写法完全一致。
     */
    private LuaValue buttonPick(String target){
        if(target==null)return LuaValue.NIL;
        LuaValue presets=presetTable();
        if(presets==null||!presets.istable())return LuaValue.NIL;
        String key=Function.loadString(getContext(),buttonPref(target),"");
        if(key==null||key.trim().isEmpty())return LuaValue.NIL;
        LuaValue value=presets.get(key.trim());
        return value.istable()?value:LuaValue.NIL;
    }
    /** 绑定项在菜单里显示的名字：优先 label，其次去掉 .lua 的文件名。 */
    private String presetLabel(LuaValue action){
        String label=action.istable()?action.get("label").optjstring(""):"";
        if(!label.isEmpty())return label;
        return presetCommandName(action);
    }
    /** command 去掉目录和 .lua 后缀，作为没有 label 时的兜底名字。 */
    private String presetCommandName(LuaValue action){
        String command=action.istable()?action.get("command").optjstring(""):"";
        if(command.isEmpty()){
            String send=action.istable()?action.get("send").optjstring(""):"";
            return send;
        }
        return command.replaceFirst("^.*/","").replaceFirst("\\.lua$","");
    }
    /**
     * 执行绑定的 preset_keys 项。
     *
     * 不塞 label：Event 的表原样来自 preset_keys，塞了 label 再走 function 事件，
     * 会让下游把它当成「带 label 的函数调用」。label 只用于菜单显示。
     */
    private void runPreset(LuaValue action){
        if(disposed||action==null||!action.istable())return;
        // 复制一份，避免下游改动污染主题里 preset_keys 的原型表
        LuaTable copy=new LuaTable();
        for(LuaValue key:action.checktable().keys())copy.set(key,action.get(key));
        close.run();service.onEvent(new Event(copy));
    }
    /**
     * 白名单里的 command：lua 脚本，以及 run（打开 App / 网址）。
     *
     * 只要这两类 —— date / filter / gpt / deploy / sync / commit / add_phrase 这些
     * 内建指令不进候选池。它们要么参数差异极大（date 的格式串、filter 的笔画），
     * 要么本身就是菜单里已经在用的东西，列出来只是噪音。
     */
    private static final java.util.Set<String> PRESET_COMMANDS=
            new java.util.HashSet<>(java.util.Arrays.asList("run"));
    /** 白名单里的 send：切换键盘 / 打开设置页 / 切 Rime 状态。 */
    private static final java.util.Set<String> PRESET_SENDS=
            new java.util.HashSet<>(java.util.Arrays.asList("Eisu_toggle","SETTINGS","Mode_switch"));
    /**
     * 这一项进不进长按候选池 —— 固定白名单，五类：
     *
     *   ① command 以 .lua 结尾      脚本（nongli.lua 这类）
     *   ② command = run             打开 App / 网址
     *   ③ send = Eisu_toggle        切键盘（符号/数字/字母/剪贴板/短语…）
     *   ④ send = SETTINGS           打开设置页（配色/主题/方案/键盘…）
     *   ⑤ send = Mode_switch        切 Rime 状态（中英/全半角/简繁/单手/悬浮…）
     *
     * 为什么不再「有任何可执行字段就收」：那样池子里会混进上百项 send 键码
     * （BRIGHTNESS_DOWN / CALENDAR / POWER / BackSpace / Left …），
     * 它们对「把这个键改成什么」几乎没有参考价值，还把真正的五类淹掉了。
     */
    private boolean presetRunnable(LuaValue action){
        if(!action.istable())return false;
        String command=action.get("command").optjstring("").trim();
        if(command.endsWith(".lua"))return true;
        if(PRESET_COMMANDS.contains(command))return true;
        return PRESET_SENDS.contains(action.get("send").optjstring("").trim());
    }
    /**
     * 收集 preset_keys 里所有可执行的项，供长按挑选。
     *
     * preset_keys 带 __index 元表（主题覆盖 + 默认主题兜底），keys() 只给本表的键。
     * 所以本表和 __index 原表各走一遍，否则会漏掉从默认主题继承的项。
     * 用 rawget 取元表里的原表：get 会再走一遍 __index，这里要的正是那一层。
     */
    private void collectPresetScripts(java.util.List<String> outKeys,java.util.List<LuaValue> actions,java.util.Set<String> seen){
        collectPresetScripts(presetTable(),outKeys,actions,seen);
    }
    /**
     * 取 __index 指向的原表；不在这里标记 visited。
     * 成环由 collectPresetScripts 入口那次 seen 去重挡住，两处都标记会让父表永远取不到。
     */
    private LuaValue parentTable(LuaValue table){
        LuaValue meta=table.getmetatable();
        LuaValue parent=meta==null?LuaValue.NIL:meta.rawget("__index");
        return parent.istable()?parent:LuaValue.NIL;
    }
    private void collectPresetScripts(LuaValue table,java.util.List<String> outKeys,java.util.List<LuaValue> actions,java.util.Set<String> seen){
        if(!table.istable())return;
        // 同一个表只展开一次：既防 __index 自指/成环，也防主题表与默认表互相引用
        if(!seen.add("t@"+System.identityHashCode(table)))return;
        for(LuaValue key:table.checktable().keys()){
            String name=key.optjstring("");
            if(name.isEmpty())continue;
            LuaValue action=table.rawget(key);
            if(!action.istable())continue;
            // 只收白名单里的五类（见 presetRunnable）：
            // 脚本 / 打开 App 或网址 / 切键盘 / 打开设置页 / 切 Rime 状态。
            if(!presetRunnable(action))continue;
            if(!seen.add("k@"+name))continue;      // 主题覆盖同名项时保留主题那份
            outKeys.add(name);actions.add(action);
        }
        collectPresetScripts(parentTable(table),outKeys,actions,seen);
    }
    /**
     * 菜单里真正可用的 preset_keys 表。
     *
     * 19 号把 Key.<clinit> 里的 ThemeManager.getPresetKeys() 改成了 new LuaTable()：
     * 目的是避免编译期 luajava.bindClass(Key) 触发 clinit 回环导致进程 FATAL。
     * 代价是 —— 只要 setTheme() 没跑完（或它抛了异常、或主题脚本里 Key 先被绑定），
     * Key.presetKeys 就一直是那张空表，菜单和长按全都拿不到任何项。
     *
     * 所以这里补一层惰性兜底：表为空时向 ThemeManager 再要一次。
     * getPresetKeys() 是纯数据读取（把 themes/default/main.lua 跑在独立 env 里，
     * __index 指向已就绪的 mGlobals），不碰键盘、不碰 Rime，与 setTheme 末尾那次等价。
     */
    private LuaValue presetTable(){
        LuaValue table=Key.presetKeys;
        if(hasEntries(table))return table;
        // 兜底结果缓存一份：菜单刷新很频繁，不能每次都去跑一遍主题脚本。
        // 主题切换时 ThemeManager 会重设 Key.presetKeys，那时自然命中上面的分支。
        if(hasEntries(cachedPreset))return cachedPreset;
        try{
            LuaValue fallback=ThemeManager.getPresetKeys();
            if(hasEntries(fallback)){cachedPreset=fallback;return fallback;}
        }catch(Throwable ignored){}
        return table;
    }
    /** presetTable() 的兜底缓存，避免空表时反复执行主题脚本。 */
    private LuaValue cachedPreset=LuaValue.NIL;
    /** 表里有没有至少一个键（length() 遇到空洞会误判，用 keys() 更准）。 */
    private boolean hasEntries(LuaValue table){
        return table!=null&&table.istable()&&table.checktable().keys().length>0;
    }
    /**
     * 长按按钮：进入面板内的「长按 · 某键」页，选一个 preset_keys 项来替换点击行为。
     *
     * 为什么不用 AlertDialog：那是新建一个 Window，必须向 WindowManager 登记窗口并
     * 持有有效 window token。在「首页测试输入框」里输入时，输入法窗口挂在首页 Activity
     * 上，TrimeService.showListDialog 借不到 Activity token（PrefLauncher.mToken 为 null），
     * 掉进 else 分支用输入法窗口的 token + TYPE_APPLICATION_ATTACHED_DIALOG，
     * dialog.show() 直接抛异常，又被 showListDialog 里的 catch 吞掉 —— 表现为长按毫无反应。
     *
     * 改成在菜单面板内部切一个页面，和「工具」「脚本」那些点击就能打开的列表
     * 走同一条路（showPage → refresh → refreshBody）。面板本身已挂在窗口里，
     * 页面切换只是 View 的增删，不碰 WindowManager，自然不存在 token 问题。
     */
    private void showPresets(String target,String title){
        if(target==null||target.isEmpty())return;
        // target 就是偏好键名后缀：老四按钮是 clipboard/phrase/symbols/scripts，
        // 其余是 targetId() 的稳定标识。
        presetTarget=target;
        presetTitle=title==null||title.isEmpty()?target:title;
        showPage(Page.PRESETS);
    }
    /**
     * PRESETS 页的列表渲染。
     *
     * 列数沿用主题的 column_count（与主菜单同一套网格），条目本身恒为两行高，
     * 因此不同列也不会参差不齐。
     */
    private void refreshPresets(){
        final java.util.List<String> keys=new java.util.ArrayList<>();
        final java.util.List<LuaValue> actions=new java.util.ArrayList<>();
        try{collectPresetScripts(keys,actions,new java.util.LinkedHashSet<>());}
        catch(Throwable error){
            row(text("读取 preset_keys 失败："+error,face("schema")),dp(48));
            return;
        }
        if(keys.isEmpty()){
            // 分开提示，否则永远不知道卡在哪一步。
            LuaValue table=presetTable();
            String why;
            if(!hasEntries(table))why="preset_keys 为空（主题可能尚未加载完成，请重新打开菜单）";
            else{
                // 收集条件是固定白名单（lua / run / Eisu_toggle / SETTINGS / Mode_switch），
                // 还能一项都收不到，说明主题确实没写这几类，而不是筛选出错。
                int total=0,hit=0;
                for(LuaValue name:table.checktable().keys()){
                    LuaValue action=table.rawget(name);
                    if(!action.istable())continue;
                    total++;
                    if(presetRunnable(action))hit++;
                }
                why="preset_keys 共 "+total+" 项，其中不属于「脚本 / 打开 App / 切键盘 / 设置 / 切状态」这五类的有 "
                        +(total-hit)+" 项（这一页只列这五类）";
            }
            row(text(why,face("schema")),dp(48));
            return;
        }
        // 不按当前键的类别筛：候选池在收集阶段就已经是固定白名单了（见 presetRunnable）。
        // 按显示名排序，找起来更快
        Integer[] order=new Integer[keys.size()];
        for(int i=0;i<order.length;i++)order[i]=i;
        java.util.Arrays.sort(order,(a,b)->presetLabel(actions.get(a)).compareTo(presetLabel(actions.get(b))));
        String current=Function.loadString(getContext(),buttonPref(presetTarget),"");
        current=current==null?"":current.trim();
        // 「恢复默认」单独一行，占满整行：它是个操作而不是预设项，
        // 混进网格里会和其它项分辨不清。
        if(!current.isEmpty()){
            View cell=presetEntry("恢复默认点击",LuaValue.NIL,false,()->{
                if(disposed||page!=Page.PRESETS)return;
                Function.saveString(getContext(),buttonPref(presetTarget),"");
                Toast.makeText(getContext(),"已恢复默认按钮",Toast.LENGTH_SHORT).show();
                fingerprint="";back();
            });
            LayoutParams lp=new LayoutParams(-1,twoLineHeight(face("key")));
            lp.bottomMargin=dimension(style,"spacing",8,0,32);
            body.addView(cell,lp);
        }
        final java.util.List<View> cells=new java.util.ArrayList<>();
        for(int n=0;n<order.length;n++){
            final String presetKey=keys.get(order[n]);
            final LuaValue action=actions.get(order[n]);
            final boolean active=presetKey.equals(current);
            cells.add(presetEntry(presetKey,action,active,()->{
                if(disposed||page!=Page.PRESETS||presetTarget==null)return;
                Function.saveString(getContext(),buttonPref(presetTarget),presetKey);
                Toast.makeText(getContext(),"已将点击改为 "+presetKey,Toast.LENGTH_SHORT).show();
                fingerprint="";back();
            }));
        }
        panelUi.grid(body,cells);
    }
    /**
     * 条目高度的「两行」基准。
     *
     * 按左侧 label 的字号算两行像素高度。为什么按 label 而不是右侧小字：
     * label 字号是 0.68 倍、右侧小字是 0.36 倍，label 两行明显比小字两行高，
     * 取大的那个才能保证「两行」真的装得下，不会被裁掉。
     * 右侧小字两行比它矮，多出来的空间由 CENTER_VERTICAL 自动居中。
     */
    private int twoLineHeight(KeyStyle base){
        float labelSize=Math.max(11,Math.min(26,base.getTextSize()*0.68f));
        // 实际行高约 1.35 倍字号（含 ascent/descent 与字体自带行距），两行 2.7 倍。
        // 再加 10dp 给上下 padding 留位，避免文字贴着格子上边缘。
        return dp(labelSize*1.35f*2f)+dp(10);
    }
    /**
     * 单个条目：左边 label（可换行但最多两行），右边两行小字。
     *
     * 用 LinearLayout(HORIZONTAL) 自己拼，没有复用 panelUi.resource()：
     * 那个渲染器是「图标 + 标题 + 右箭头」的单行结构，放不下 command/option 两行小字。
     */
    private View presetEntry(final String presetKey,final LuaValue action,final boolean active,final Runnable onPick){
        KeyStyle base=face("key");
        Style box=style.getStyle("key");
        int mainColor=base.getTextColor();
        // 小字统一取主文字色再降透明度，主题不一定定义次要色
        int subColor=(mainColor&0x00FFFFFF)|0x99000000;
        // action 为 NIL 表示这不是预设项（「恢复默认点击」那种纯操作），
        // 此时 presets 里没有对应内容，直接拿 presetKey 当文字显示。
        boolean plain=!action.istable();

        LinearLayout row=new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8),dp(5),dp(6),dp(5));
        // 不设 setMinimumWidth：格子宽度已由 weight 均分，再给下限的话窄屏会破版。
        // 行高由调用方设定的固定值决定（见 twoLineHeight），这里不自己设 LayoutParams。
        row.setMinimumHeight(twoLineHeight(base));

        // 左：label，固定占 2/5 宽（右侧 3/5）。当前绑定项在名字后打勾。
        String label=plain?presetKey:presetLabel(action);
        if(label==null||label.isEmpty())label=presetKey;
        TextView name=new TextView(getContext());
        name.setText(active?label+" ✓":label);
        name.setTextColor(mainColor);
        name.setTextSize(TypedValue.COMPLEX_UNIT_DIP,Math.max(11,Math.min(26,base.getTextSize()*0.68f)));
        name.setTypeface(base.getFont());
        // label 最多显示 2 行，超出省略。
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setIncludeFontPadding(false);
        name.setGravity(Gravity.CENTER_VERTICAL);
        // 纯操作没有右侧内容，给它整行宽度，别留半截空白。
        row.addView(name,new LinearLayout.LayoutParams(plain?-2:0,-2,plain?0f:2.0f));

        if(plain){clickable(row,box,onPick);row.setContentDescription(label+"，"+label);return row;}

        // 右：command 一行、option 一行，都不带前缀。
        LinearLayout detail=new LinearLayout(getContext());
        detail.setOrientation(LinearLayout.VERTICAL);
        detail.setGravity(Gravity.CENTER_VERTICAL);
        String command=presetCommandText(action);
        String option=presetOptionText(action);
        // command 为空时用 key 兜底：至少让人看到这是哪个项，
        // 否则右半边整块空白，两列布局会显得参差不齐。
        if(command.isEmpty())command=presetKey;
        detail.addView(presetSub(command,base,subColor,0));
        // option 为空也照样占一行（空文字）：行高最大最小都是 2 行，
        // 不能因为某个项没有 option 就矮一截，否则网格会参差不齐。
        detail.addView(presetSub(option,base,subColor,1));
        LayoutParams dlp=new LayoutParams(0,-2,3.0f);
        dlp.leftMargin=dp(6);
        row.addView(detail,dlp);

        clickable(row,box,onPick);
        row.setContentDescription(label+(active?"，当前已选择":"，点击选择此预设"));
        return row;
    }
    /**
     * 条目右侧的小字行。
     *
     * 行高固定为「一行」高度：两行加起来正好是 twoLineHeight(base) 的绝大部分，
     * 这样 option 为空（空文字）时那一行仍然占位，整格高度不变。
     */
    private TextView presetSub(String value,KeyStyle base,int color,int index){
        float size=Math.max(8,Math.min(15,base.getTextSize()*0.36f));
        TextView line=new TextView(getContext());
        line.setText(value==null?"":value);
        line.setTextColor(color);
        line.setTextSize(TypedValue.COMPLEX_UNIT_DIP,size);
        line.setTypeface(base.getFont());
        line.setSingleLine(true);
        line.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        line.setIncludeFontPadding(false);
        line.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,dp(size*1.35f));
        // 第二行才加一点间距，第一行不加，避免单行时整体下沉。
        if(index>0)lp.topMargin=dp(1);
        line.setLayoutParams(lp);
        return line;
    }
    /**
     * 右侧第一行：command 的原始内容（不裁目录、不去 .lua，要看到真实内容）。
     *
     * 没有 command 就退回 send。注意 send 有两种写法：
     * 「发一个键码」（BackSpace/Left/CALENDAR）和「切键盘」（Eisu_toggle），
     * 后者光看 send 完全分不出符号/数字/剪贴板/短语，真正的区别在 select 上 ——
     * 所以第二行会把 select 顶上来（见 presetOptionText）。
     */
    private String presetCommandText(LuaValue action){
        if(!action.istable())return "";
        String command=action.get("command").optjstring("").trim();
        if(command.isEmpty())command=action.get("send").optjstring("").trim();
        return command;
    }
    /**
     * 右侧第二行：优先 option，取不到就按 select → toggle → text → commit → description 逐级回退。
     *
     * 上游 preset_keys 里 option 并非都有：它只是「命令的参数」（Date 的 yyyy-MM-dd、
     * run 的包名）。像 Keyboard_symbols 这种 send=Eisu_toggle + select=symbols 的项
     * 压根没有 option，只认 option 的话这一行全空，9 个切换键盘的项在列表里长得一模一样。
     * select 才是它们之间唯一的区别，所以 option 空时必须把它顶到第二行来。
     * 最后再退到 description：BackSpace 这类只发键码的项前几项全空，靠它填上「退格」。
     */
    private String presetOptionText(LuaValue action){
        if(!action.istable())return "";
        for(String field:PRESET_OPTION_FIELDS){
            String value=action.get(field).optjstring("").trim();
            if(!value.isEmpty())return value;
        }
        return "";
    }

    private void row(View view,int height){LayoutParams lp=new LayoutParams(-1,height);lp.bottomMargin=dimension(style,"spacing",8,0,32);body.addView(view,lp);}
}
