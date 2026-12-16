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

/** A native key-area panel; mandatory Rime controls are separate from editable menu.keys. */
public final class MenuKeyboardView extends LinearLayout {
    private final TrimeService service;
    private final Runnable close;
    private final Style style;
    private final MenuPanelUi panelUi;
    private final LinearLayout header,body;
    private final ScrollView scroll;
    private final java.util.Set<String> menuOptions;
    private enum Page { MENU,GROUPS,SCHEMES,THEMES,STYLES,SCRIPTS,TOOLS,PRESETS }
    private Page page=Page.MENU;
    private MenuAppearanceChoices appearance;
    private MenuGroupChoices groups;
    private MenuResourceChoices resources;
    /**
     * 长按进入 PRESETS 页时，正在改的是哪个按钮 —— 也是偏好键名的后缀。
     *
     * 老四按钮（剪贴板/短语/符号/脚本）沿用原来的 slot 名，
     * 这样已经存进偏好的绑定不会因为这次扩展而失效；
     * 其它键用 targetId() 生成的稳定标识。
     */
    private String presetTarget=null;
    /** 本次长按要筛选的功能类别（见 presetCategory 方法）；空串表示不过滤。 */
    private String presetFilter="";
    /** 长按设置页标题里显示的这个键的名字。 */
    private String presetTitle="";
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
        menuOptions=MenuKeyState.toggles(style.get("keys"),presetTable());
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
        String title=page==Page.GROUPS?"选择方案组":page==Page.SCHEMES?"选择输入方案":page==Page.THEMES?"选择主题":page==Page.STYLES?"选择样式":page==Page.SCRIPTS?"脚本":page==Page.TOOLS?"工具":page==Page.PRESETS?"长按 · "+presetTitle:"菜单";
        header.removeAllViews();header.addView(panelUi.header(title,page!=Page.MENU,this::back,()->edit(true)),new LayoutParams(-1,-1));
    }
    private void showPage(Page target){page=target;fingerprint="";refresh();scroll.scrollTo(0,0);}
    public void showSchemes(){showPage(Page.SCHEMES);}
    private void showGroups(){groups=new MenuGroupChoices();showPage(Page.GROUPS);}
    private void showAppearance(boolean themes){appearance=new MenuAppearanceChoices(themes);showPage(themes?Page.THEMES:Page.STYLES);}
    private void showResources(boolean tools){resources=new MenuResourceChoices(tools);showPage(tools?Page.TOOLS:Page.SCRIPTS);}
    public void back(){if(page!=Page.MENU){appearance=null;groups=null;resources=null;presetTarget=null;presetFilter="";presetTitle="";showPage(Page.MENU);}else close.run();}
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
            }else if(event.getCode()==KeyEvent.KEYCODE_PROG_RED){showAppearance(false);return;}
        }
        close.run();service.onEvent(event);
    }
    public void dispose(){disposed=true;removeCallbacks(refreshTask);}
    public void requestRefresh(){if(disposed)return;removeCallbacks(refreshTask);postDelayed(refreshTask,24);}
    @Override protected void onDetachedFromWindow(){removeCallbacks(refreshTask);super.onDetachedFromWindow();}
    private void edit(boolean buttons){
        File file=new File(Config.getStyleDir(Config.getStyle()),"main.lua");
        if(!file.isFile()){Toast.makeText(getContext(),"当前样式文件不存在，请在资源管理中选择样式",Toast.LENGTH_SHORT).show();return;}
        close.run();
        Intent intent=new Intent(getContext(),EditorActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(EditorActivity.MODE,1).putExtra(EditorActivity.EXTRA_FILE,file.getAbsolutePath())
                .putExtra(EditorActivity.EXTRA_PALETTE_GROUP,"menu").putExtra(EditorActivity.EXTRA_MANAGE_BUTTONS,buttons);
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
        // filter 也要并进来：同一个键换了类别，列表内容完全不同，不能复用上一份渲染。
        if(page==Page.PRESETS){
            stamp.append("|target=").append(presetTarget==null?"":presetTarget);
            stamp.append("|filter=").append(presetFilter==null?"":presetFilter);
            stamp.append("|bind=").append(presetTarget==null?"":String.valueOf(Function.loadString(getContext(),buttonPref(presetTarget),"")));
        }
        if(snapshot!=null){stamp.append(snapshot.schemaId).append(snapshot.options);for(SchemaItem item:snapshot.schemes)stamp.append(item.getId()).append(item.getName());for(MenuSnapshot.Option opt:snapshot.switches)stamp.append(opt.index).append(opt.label).append(opt.nextLabel);}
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
        if(snapshot==null){row(text("输入引擎尚未就绪",face("key")),dp(40));return;}
        if(snapshot.switches.isEmpty())row(text("当前方案没有可显示的开关",face("switch")),dp(40));
        else{
            String[][] states=new String[snapshot.switches.size()][2];Runnable[] switchActions=new Runnable[states.length];int index=0;
            for(MenuSnapshot.Option option:snapshot.switches){
                states[index]=new String[]{option.label,option.nextLabel};
                switchActions[index++]=()->{rime.toggleMenuSwitch(snapshot.schemaId,option.index);fingerprint="";refresh();};
            }
            panelUi.options(body,states,switchActions,dimension(style.getStyle("switch"),"height",44,36,100),dimension(style,"spacing",8,0,32));
        }
        LayoutParams divider=new LayoutParams(-1,dp(1));divider.bottomMargin=dp(6);body.addView(panelUi.divider(),divider);
        LuaValue keys=style.get("keys").opttable(new LuaTable());int columns=Math.max(1,Math.min(8,style.getInt("column_count",4)));
        int spacing=dimension(style,"spacing",8,0,32),height=dimension(style,"item_height",64,44,160);
        LinearLayout line=null;int count=0;
        for(int i=1;i<=keys.length();i++){
            // event 会被下面的点击 lambda 捕获，必须是 final：JDK8 的 effectively-final
            // 要求变量只赋值一次，而它在 try 里赋值、外面还要用，显式写 final 最稳。
            final LuaValue entry=keys.get(i);final Event event;
            try{LuaValue click=entry.istable()?entry.get("click"):LuaValue.NIL;event=click.isnil()?(entry.istable()?new Event(entry):new Event(entry.tojstring())):click.istable()?new Event(click):new Event(click.tojstring());}catch(Exception e){continue;}
            if(count++%columns==0){line=new LinearLayout(getContext());MenuPanelUi.allowShadows(line);row(line,height);}
            String fallback=toggleEvent(event)?"按钮 "+i:event.getLabel();
            if(fallback==null||fallback.isEmpty())fallback="按钮 "+i;
            MenuKeyState.Display display=MenuKeyState.resolve(entry,presetTable(),fallback,snapshot::option);
            KeyStyle key=face("key");LuaValue named=entry.istable()?entry.get("style"):LuaValue.NIL;
            if(named.type()==LuaValue.TSTRING)key=ThemeManager.getStyle().getKeyStyle(named.tojstring(),key);
            final String slot=buttonSlot(event,entry);
            // 每个键都要有稳定的身份：老四按钮用原 slot 名（存进偏好的绑定不能失效），
            // 其它键用 targetId() 拼的稳定标识（见该方法注释）。
            final String target=slot!=null?slot:targetId(event,entry,i);
            final LuaValue picked=buttonPick(target);
            // 改过点击行为后，按钮文字直接显示改后的 label，而不是「原标签 → 新标签」。
            // 「→」那种写法在窄格子里挤成两截，长的 script 名还会把原标签截掉，
            // 反而看不出当前到底是哪个。
            String shown=picked.isnil()?display.label:presetLabel(picked);
            if(shown.isEmpty())shown=display.label;
            View tile=panelUi.tile(shown,display.icon,display.fallback,key.getTable(),display.current,display.next,()->{
                LuaValue chosen=buttonPick(target);
                if(chosen.isnil())activate(event);else runPreset(chosen);
            });
            // 所有键都挂长按，不再限于原来那四个按钮。长按列表按这个键自己的类别过滤，
            // 只列同类的 preset_keys 项（见 presetCategory）。
            // category 和 caption 必须在进 lambda 之前算好：lambda 里只能引用
            // effectively-final 的变量，而 event/entry 已经是 final、fallback 被重新赋过值，
            // display 是循环内每轮新建的局部变量（不满足 effectively-final 的引用条件）。
            final String category=presetCategory(event,entry);
            final String caption=display.label==null||display.label.isEmpty()?fallback:display.label;
            tile.setOnLongClickListener(v->{
                if(disposed)return true;
                showPresets(target,category,caption);
                return true;
            });
            LayoutParams lp=new LayoutParams(0,-1,1);lp.setMargins(spacing/2,0,spacing/2,0);line.addView(tile,lp);
        }
        if(line!=null){int remainder=count%columns;for(int n=remainder;n>0&&n<columns;n++)line.addView(new View(getContext()),new LayoutParams(0,-1,1));}
    }
    /**
     * 老四按钮的 slot 名（clipboard/phrase/symbols/scripts）。
     *
     * 现在长按已经对**所有**键开放，这个方法只用来做一件事：
     * 认出那四个老按钮，让它们继续用原来的偏好键名，已经存进去的绑定不会失效。
     * 其它键一律走 targetId()。
     *
     * 判据分两步，第二步是修「长按弹不出来」的关键：
     *
     * ① 先看 Event 自己解析出来的 select/option/code。
     * ② 解析不出来时，**回到主题里那条原始配置**再解析一次。
     *
     * 为什么需要 ②：菜单 keys 里的每一项都可能是字符串引用，
     * 例如 `menu.keys = { "Keyboard_clipboard" }`。这种写法要靠
     * Event(String) 去 Key.presetKeys 里查表才能拿到 select，
     * 而 19 号把 presetKeys 改成惰性填充之后，只要 setTheme() 没跑完
     * （或主题脚本先 bindClass(Key) 触发 clinit），它就是一张空表——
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
     * 为什么不能直接用下标当身份：菜单 keys 是可以被主题改顺序、增删的，
     * 下标一变，之前存的绑定就跑到别的键身上去了，看起来像「自己乱改」。
     * 也不能用 label：label 是可以本地化/被主题覆盖的文本，同样不稳。
     *
     * 所以按优先级取「这条配置自己写出来的内容」做指纹：
     *   ① send + select + option + command（最能区分的一条）
     *   ② 退到 label
     *   ③ 再退到下标（只在什么都没写的时候发生）
     * 内容一样的两条配置本来就是同一个行为，绑在一起也不会错。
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
     * 这个键属于哪一类功能 —— 长按列表按它筛选，只列同类项。
     *
     * 分类规则（按优先级，先命中先返回）：
     *   ① command 以 .lua 结尾 → "cmd:lua"：所有脚本归一组。
     *      （脚本名千差万别，date.lua 和 nongli.lua 之间没什么可替换的共性，
     *       但用户想换「另一个脚本」时，脚本池才是最相关的候选。）
     *   ② command 有值但不是 .lua → "cmd:"+command：
     *      date 归 date、run 归 run、filter 归 filter。
     *      这几个的内部参数（option）差异很大，混在一起选毫无意义。
     *   ③ 没有 command，就用 send 分组 → "send:"+send：
     *      Mode_switch 一组、Eisu_toggle 一组、SETTINGS 一组，各自对应。
     *   ④ 都没有，退到 text / commit 各自一组。
     *   ⑤ 全都空 → 返回空串，调用方不作过滤（这种键本来也没什么可换的）。
     *
     * 为什么按 command/send 而不是按 label：label 只是显示文字，
     * 「农历」在不同主题里可能叫「农历日期」，但它们的 command 都是 nongli.lua。
     */
    private String presetCategory(LuaValue action){
        if(!action.istable())return "";
        String command=action.get("command").optjstring("").trim();
        if(!command.isEmpty())return command.endsWith(".lua")?"cmd:lua":"cmd:"+command;
        String send=action.get("send").optjstring("").trim();
        if(!send.isEmpty())return "send:"+send;
        if(!action.get("text").optjstring("").trim().isEmpty())return "text";
        if(!action.get("commit").optjstring("").trim().isEmpty())return "commit";
        return "";
    }
    /**
     * 同上，但从菜单里的原始 entry 取（可能是指向 preset_keys 的字符串引用）。
     *
     * action 解析不出表时直接返回空串（= 不过滤），**不要退回按 code 分组**：
     * presetCategory(LuaValue) 给出的类别是 "send:Mode_switch" 这种字符串，
     * 而 Event 只暴露解析后的 code（int），拼出来是 "send:47"，
     * 两者永远匹配不上，过滤必然筛空。返回空串让调用方把全部列出来，
     * 也比「按一个匹配不上的类别去筛」诚实。
     */
    private String presetCategory(Event event,LuaValue entry){
        LuaValue action=MenuKeyState.action(entry,presetTable());
        if(action.istable())return presetCategory(action);
        String command=event.getCommand()==null?"":event.getCommand().trim();
        if(!command.isEmpty())return command.endsWith(".lua")?"cmd:lua":"cmd:"+command;
        return "";
    }
    /**
     * 读回该按钮绑定的 preset_keys 项；没绑定返回 LuaValue.NIL。
     *
     * 偏好里存的是 preset_keys 的【键名】（如 LunarDate），不是文件名。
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
     * 不再塞 label：Event 的表原样来自 preset_keys，塞了 label 再走 function 事件，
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
     * 找出「全池里只有它自己一项」的类别。
     *
     * 用途：send 类里有大量项各自占一个 send 码（BRIGHTNESS_DOWN / CALENDAR / POWER /
     * BackSpace / Left / Right / Escape …），每一条都是自成一类。
     * 如果严格按类别筛，长按它们只会看到自己一项，等于「没有可替换的东西」。
     * 把这些单例并成一组（见 normalizeCategory）才有得挑。
     */
    private java.util.Set<String> singletonCategories(java.util.List<LuaValue> actions){
        java.util.Map<String,Integer> counts=new java.util.HashMap<>();
        for(LuaValue action:actions){
            String category=presetCategory(action);
            if(category.isEmpty())continue;
            counts.put(category,counts.containsKey(category)?counts.get(category)+1:1);
        }
        java.util.Set<String> out=new java.util.HashSet<>();
        for(java.util.Map.Entry<String,Integer> entry:counts.entrySet()){
            if(entry.getValue()==1)out.add(entry.getKey());
        }
        return out;
    }
    /**
     * 把「自成一类的 send 项」统一改名为 send 组。
     *
     * 只动 send 类，不动 cmd 类：cmd 的每一类（date / run / filter / gpt …）
     * 内部 option 差异很大，`Date` 的 `yyyy-MM-dd` 和 `Time` 的 `HH=mm=ss`
     * 混在一起本来就已经够乱了，再和 `Deploy`/`Sync` 这种无参命令并一起毫无意义。
     * 而 send 类里那些单例（亮度、日历、电源、左右箭头…）本质都是「发一个键码」，
     * 归成一组互相替换是合理的。
     */
    private String normalizeCategory(String category,java.util.Set<String> singletons){
        if(category==null||category.isEmpty())return "";
        if(!category.startsWith("send:"))return category;
        return singletons.contains(category)?"send:其它":category;
    }
    /**
     * 这一项能不能当按钮的点击行为用。
     *
     * 原来只收 `command` 以 .lua 结尾的项，那是「长按只服务四个按钮」时代的写法：
     * 那时唯一的诉求是「换一个脚本来跑」，内建指令确实没意义。
     *
     * 现在长按开给了菜单里**所有键**，并且按类别筛选，这条限制就成了硬伤 ——
     * 收集阶段就把内建指令全扔了，后面按 `cmd:date` / `send:Mode_switch` 去筛时
     * 候选池里只剩 lua，于是**每个键的长按列表都只有 lua 脚本**。
     *
     * 所以现在反过来：只要这一项「能做点什么」就收，一条都不预先扔，
     * 交给 presetCategory() 分类、由调用方按类筛。
     * 真正无法执行的（什么字段都没有的空壳）才排除。
     */
    private boolean presetRunnable(LuaValue action){
        if(!action.istable())return false;
        return !action.get("command").optjstring("").trim().isEmpty()
                ||!action.get("send").optjstring("").trim().isEmpty()
                ||!action.get("text").optjstring("").trim().isEmpty()
                ||!action.get("commit").optjstring("").trim().isEmpty()
                ||action.get("toggle").optjstring("").trim().length()>0;
    }
    /**
     * 收集 preset_keys 里所有可执行的项，供长按挑选。
     *
     * 为什么不再用 MenuResourceChoices：
     *   它枚举的是磁盘 scripts 目录，和键盘上真正能用的 preset_keys 不是一套；
     *   脚本一多，构造时要把整目录连 label 一起解析，长按明显卡顿，长列表也不好翻。
     *
     * 这里只取 preset_keys 里已经声明的项，量级小、且天然带 label，
     * 更贴近「键盘上能直接点的东西」这个语义。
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
            // 不再只收 command 以 .lua 结尾的项。
            // preset_keys 里能用的东西远不止脚本：Date/Time/TrimeApp/Deploy/Filter_h…
            // 全都是 command 但没有 .lua 后缀，旧过滤把它们全挡在外面，
            // 于是长按列表里只剩寥寥几个 .lua，看着像「长按坏了」。
            // 现在只排掉「什么都不做」的项。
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
     * 代价是——只要 setTheme() 没跑完（或它抛了异常、或主题脚本里 Key 先被绑定），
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
     * 长按按钮：进入面板内的「长按设置」页，选一个 preset_keys 项来替换点击行为。
     *
     * 【2026-12-16】原来这里弹的是 AlertDialog，也就是新建一个 Window，
     * 必须向 WindowManager 登记窗口并持有有效 window token。而在
     * 「首页测试输入框」里输入时，输入法窗口挂在首页 Activity 上，
     * TrimeService.showListDialog 借不到 Activity token（PrefLauncher.mToken 为 null），
     * 掉进 else 分支用输入法窗口的 token + TYPE_APPLICATION_ATTACHED_DIALOG，
     * dialog.show() 直接抛异常，又被 showListDialog 里的 catch 吞掉 —— 表现为「长按毫无反应」。
     *
     * 改法：不再开新窗口，改成在菜单面板内部切一个页面，和「工具」「脚本」那些
     * 点击就能打开的列表走同一条路（showPage → refresh → refreshBody）。
     * 面板本身已经挂在窗口里了，页面切换只是 View 的增删，不碰 WindowManager，
     * 自然不存在 token 问题。这也是用户提的「改成和点击出来的列表一样」。
     */
    private void showPresets(String target,String filter,String title){
        if(target==null||target.isEmpty())return;
        // target 就是偏好键名后缀：老四按钮是 clipboard/phrase/symbols/scripts，
        // 其余是 targetId() 的稳定标识。
        presetTarget=target;
        presetFilter=filter==null?"":filter;
        presetTitle=title==null||title.isEmpty()?target:title;
        showPage(Page.PRESETS);
    }
    /**
     * PRESETS 页的列表渲染。
     *
     * 这里刻意不做「建 View 失败就退化」那套兜底了 —— 旧代码是在弹窗里渲染，
     * 构造 View 抛一次异常就会让整个 dialog 静默失败，所以当时才要 fallbackItem。
     * 现在渲染在面板内部，异常会照常暴露在日志里，不必再遮。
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
                // 现在收集条件已经放宽到「有任何可执行字段就收」，
                // 还能收不到东西，基本只剩「全是空壳」这一种可能。
                int total=0,mute=0;
                for(LuaValue name:table.checktable().keys()){
                    LuaValue action=table.rawget(name);
                    if(!action.istable())continue;
                    total++;
                    if(!presetRunnable(action))mute++;
                }
                why=mute==total
                    ? "preset_keys 有 "+total+" 项，但都不可执行（缺 command/send/text/commit/toggle）"
                    : "preset_keys 有 "+total+" 项，收集环节没有收进来（详见日志）";
            }
            row(text(why,face("schema")),dp(48));
            return;
        }
        // 按这个键的类别筛选：只列同类的项。
        // 例如 date 类只列 command=date 的那些、Mode_switch 只列 send=Mode_switch 的。
        //
        // 关键一步：先算出每个类别在全池里有多少项，再把「send 类里只有它自己一项」的
        // 全部并成一个 send:其它 组（见 normalizeCategory）。
        // 不这么做的话，BackSpace / Left / CALENDAR / POWER 这些各占一个 send 码的项
        // 会各自成为一个只有 1 项的类别 —— 长按它们只看到自己，等于没有可替换项。
        // 并成一组后才真的能互相替换（这正是「按类别筛」的意义）。
        final java.util.Set<String> singletons=singletonCategories(actions);
        final String filter=presetFilter==null?"":presetFilter;
        if(!filter.isEmpty()){
            final String wanted=normalizeCategory(filter,singletons);
            final java.util.List<String> keptKeys=new java.util.ArrayList<>();
            final java.util.List<LuaValue> keptActions=new java.util.ArrayList<>();
            for(int i=0;i<keys.size();i++){
                if(wanted.equals(normalizeCategory(presetCategory(actions.get(i)),singletons))){
                    keptKeys.add(keys.get(i));keptActions.add(actions.get(i));
                }
            }
            // 真的一项都没筛到时才退回全部 —— 这通常意味着主题给这个键配了
            // preset_keys 里不存在的自定义 command，此时列全部才可能挑到替代项。
            if(!keptKeys.isEmpty()){
                keys.clear();keys.addAll(keptKeys);
                actions.clear();actions.addAll(keptActions);
            }
        }
        // 按显示名排序，找起来更快
        Integer[] order=new Integer[keys.size()];
        for(int i=0;i<order.length;i++)order[i]=i;
        java.util.Arrays.sort(order,(a,b)->presetLabel(actions.get(a)).compareTo(presetLabel(actions.get(b))));
        String current=Function.loadString(getContext(),buttonPref(presetTarget),"");
        current=current==null?"":current.trim();
        // 「恢复默认」单独一行，占满整行：它是个操作而不是预设项，
        // 塞进两列网格里会和其它项混在一起，不好找。
        if(!current.isEmpty()){
            KeyStyle cellBase=face("key");
            LinearLayout line=new LinearLayout(getContext());
            line.setOrientation(LinearLayout.HORIZONTAL);
            View cell=presetEntry("恢复默认点击",LuaValue.NIL,false,()->{
                if(disposed||page!=Page.PRESETS)return;
                Function.saveString(getContext(),buttonPref(presetTarget),"");
                Toast.makeText(getContext(),"已恢复默认按钮",Toast.LENGTH_SHORT).show();
                fingerprint="";back();
            });
            presetCell(line,cell,cellBase);
            presetCell(line,new View(getContext()),cellBase);   // 右侧留空，保持半宽对齐
            LayoutParams lp=new LayoutParams(-1,-2);
            lp.bottomMargin=dimension(style,"spacing",8,0,32);
            body.addView(line,lp);
        }
        // 两列网格：n 为偶数开新行，奇数补一个空占位对齐。
        final KeyStyle cellBase=face("key");
        LinearLayout line=null;
        for(int n=0;n<order.length;n++){
            final String presetKey=keys.get(order[n]);
            final LuaValue action=actions.get(order[n]);
            final boolean active=presetKey.equals(current);
            if(n%2==0){
                line=new LinearLayout(getContext());
                line.setOrientation(LinearLayout.HORIZONTAL);
                LayoutParams lp=new LayoutParams(-1,-2);
                lp.bottomMargin=dimension(style,"spacing",8,0,32);
                body.addView(line,lp);
            }
            presetCell(line,presetEntry(presetKey,action,active,()->{
                if(disposed||page!=Page.PRESETS||presetTarget==null)return;
                Function.saveString(getContext(),buttonPref(presetTarget),presetKey);
                Toast.makeText(getContext(),"已将点击改为 "+presetKey,Toast.LENGTH_SHORT).show();
                fingerprint="";back();
            }),cellBase);
            if(n%2==1)line=null;
        }
        if(line!=null)presetCell(line,new View(getContext()),cellBase);   // 奇数项：最后补空占位
    }
    /**
     * 长按设置页的条目：两列网格。
     *
     * 布局：左边 label，右边两行小字分别是 command 和 option 的**内容**。
     * 按用户要求不写「command:」「option:」这类前缀 —— 两行的位置本身
     * 就说明了谁是谁，加了前缀反而把有用的内容挤窄。
     *
     * 两列而不是一列：预设项通常有十几个，一列竖排要滑很久；
     * 两列（每列半宽）在手机上刚好够放下一条 command。
     */
    /**
     * 把 cell 放进当前行，固定占 1/2 宽、固定两行高。
     *
     * 高度写死成 twoLineHeight(base)（而不是 wrap_content）：这是「最大和最小都是 2 行」
     * 的落实处 —— 同一行两个格子高度必然一致，不同行的格子也一致，网格不会参差不齐。
     */
    private void presetCell(LinearLayout line,View cell,KeyStyle base){
        int spacing=dimension(style,"spacing",8,0,32);
        LayoutParams lp=new LayoutParams(0,twoLineHeight(base),1);
        lp.setMargins(spacing/2,0,spacing/2,0);
        line.addView(cell,lp);
    }
    /**
     * 条目高度的「两行」基准。
     *
     * 按**左侧 label** 的字号算两行像素高度。为什么按 label 而不是右侧小字：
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
     * 单个条目：左边 label（半宽，可换行但最多两行），右边两行小字。
     *
     * 用 LinearLayout(HORIZONTAL) 自己拼，没有复用 panelUi.resource()：
     * 那个渲染器是「图标 + 标题 + 右箭头」的单行结构，放不下 command/option 两行小字，
     * 硬塞会把右侧箭头占的位置浪费掉。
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
        // 不设 setMinimumWidth：格子宽度已由 presetCell 的 weight 1 均分（两列各一半），
        // 再给 140dp 下限的话，窄屏上每个格子会被撑到 140dp 宽，两列塞不下直接破版，
        // 「label 占 2/5」也就随之失效了。
        // 行高最大最小都是 2 行：高度由 presetCell 统一的固定值决定（见 twoLineHeight），
        // 这里不再自己设 LayoutParams —— 否则会被 presetCell 覆盖，白写。
        row.setMinimumHeight(twoLineHeight(base));

        // 左：label，固定占 2/5 宽（右侧 3/5）。当前绑定项在名字后打勾。
        String label=plain?presetKey:presetLabel(action);
        if(label==null||label.isEmpty())label=presetKey;
        TextView name=new TextView(getContext());
        name.setText(active?label+" ✓":label);
        name.setTextColor(mainColor);
        name.setTextSize(TypedValue.COMPLEX_UNIT_DIP,Math.max(11,Math.min(26,base.getTextSize()*0.68f)));
        name.setTypeface(base.getFont());
        // 行高上下限都是 2 行：label 最多显示 2 行，超出省略。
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
    /** command 的原始内容（不裁目录、不去 .lua，用户要看到真实内容）。 */
    private String presetCommandText(LuaValue action){
        if(!action.istable())return "";
        String command=action.get("command").optjstring("").trim();
        if(command.isEmpty())command=action.get("send").optjstring("").trim();
        return command;
    }
    /** option 的原始内容。 */
    private String presetOptionText(LuaValue action){
        return action.istable()?action.get("option").optjstring("").trim():"";
    }

    private void row(View view,int height){LayoutParams lp=new LayoutParams(-1,height);lp.bottomMargin=dimension(style,"spacing",8,0,32);body.addView(view,lp);}
}
