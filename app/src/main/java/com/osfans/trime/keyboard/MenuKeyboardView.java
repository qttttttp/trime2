package com.osfans.trime.keyboard;

import android.app.AlertDialog;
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
    private enum Page { MENU,GROUPS,SCHEMES,THEMES,STYLES,SCRIPTS,TOOLS }
    private Page page=Page.MENU;
    private MenuAppearanceChoices appearance;
    private MenuGroupChoices groups;
    private MenuResourceChoices resources;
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
        String title=page==Page.GROUPS?"选择方案组":page==Page.SCHEMES?"选择输入方案":page==Page.THEMES?"选择主题":page==Page.STYLES?"选择样式":page==Page.SCRIPTS?"脚本":page==Page.TOOLS?"工具":"菜单";
        header.removeAllViews();header.addView(panelUi.header(title,page!=Page.MENU,this::back,()->edit(true)),new LayoutParams(-1,-1));
    }
    private void showPage(Page target){page=target;fingerprint="";refresh();scroll.scrollTo(0,0);}
    public void showSchemes(){showPage(Page.SCHEMES);}
    private void showGroups(){groups=new MenuGroupChoices();showPage(Page.GROUPS);}
    private void showAppearance(boolean themes){appearance=new MenuAppearanceChoices(themes);showPage(themes?Page.THEMES:Page.STYLES);}
    private void showResources(boolean tools){resources=new MenuResourceChoices(tools);showPage(tools?Page.TOOLS:Page.SCRIPTS);}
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
        if(snapshot!=null){stamp.append(snapshot.schemaId).append(snapshot.options);for(SchemaItem item:snapshot.schemes)stamp.append(item.getId()).append(item.getName());for(MenuSnapshot.Option opt:snapshot.switches)stamp.append(opt.index).append(opt.label).append(opt.nextLabel);}
        if(stamp.toString().equals(fingerprint))return;fingerprint=stamp.toString();
        heading();body.removeAllViews();refreshBody(rime,snapshot);MenuPanelUi.insetShadows(scroll,body);
    }
    private void refreshBody(Rime rime,MenuSnapshot snapshot){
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
            final LuaValue picked=buttonPick(slot);
            // 改过点击行为后，按钮文字直接显示改后的 label，而不是「原标签 → 新标签」。
            // 「→」那种写法在窄格子里挤成两截，长的 script 名还会把原标签截掉，
            // 反而看不出当前到底是哪个。
            String shown=picked.isnil()?display.label:presetLabel(picked);
            if(shown.isEmpty())shown=display.label;
            View tile=panelUi.tile(shown,display.icon,display.fallback,key.getTable(),display.current,display.next,()->{
                LuaValue chosen=buttonPick(slot);
                if(chosen.isnil())activate(event);else runPreset(chosen);
            });
            if(slot!=null)tile.setOnLongClickListener(v->{if(!disposed)chooseButtonPreset(slot);return true;});
            LayoutParams lp=new LayoutParams(0,-1,1);lp.setMargins(spacing/2,0,spacing/2,0);line.addView(tile,lp);
        }
        if(line!=null){int remainder=count%columns;for(int n=remainder;n>0&&n<columns;n++)line.addView(new View(getContext()),new LayoutParams(0,-1,1));}
    }
    /**
     * 菜单里可以用长按改点击行为的四个按钮（与主题默认标签一致）。
     * 只有这四类会挂长按监听，避免误改其它键。
     *
     * 判据分两步，第二步是这次修「长按弹不出来」的关键：
     *
     * ① 先看 Event 自己解析出来的 select/option/code。
     * ② 解析不出来时，**回到主题里那条原始配置**再解析一次。
     *
     * 为什么需要 ②：菜单 keys 里的每一项都可能是字符串引用，
     * 例如 `menu.keys = { "Keyboard_clipboard" }`。这种写法要靠
     * Event(String) 去 Key.presetKeys 里查表才能拿到 select，
     * 而 19 号把 presetKeys 改成惰性填充之后，只要 setTheme() 没跑完
     * （或主题脚本先 bindClass(Key) 触发 clinit），它就是一张空表——
     * select 解析成空串，slot 为 null，长按监听**根本不会被挂上**。
     * 于是用户按下去毫无反应，连 Toast 都没有，正是当前的现象。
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
    private String buttonPref(String slot){return "menu_button_script_"+slot;}
    private String buttonSlotName(String slot){
        if("clipboard".equals(slot))return "剪贴板";
        if("phrase".equals(slot))return "常用语";
        if("symbols".equals(slot))return "符号";
        if("scripts".equals(slot))return "脚本";
        return slot;
    }
    /**
     * 读回该按钮绑定的 preset_keys 项；没绑定返回 LuaValue.NIL。
     *
     * 偏好里存的是 preset_keys 的【键名】（如 LunarDate），不是文件名。
     * 这样重置原型即恢复默认，且和主题里 override 的写法完全一致。
     */
    private LuaValue buttonPick(String slot){
        if(slot==null)return LuaValue.NIL;
        LuaValue presets=presetTable();
        if(presets==null||!presets.istable())return LuaValue.NIL;
        String key=Function.loadString(getContext(),buttonPref(slot),"");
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
     * 长按列表条目的三行内容：标题 / command / option。
     *
     * 光看 label 不够：preset_keys 里同一个 label 出现多次是常态
     * （两个「农历」、好几个「编码」），分不清点哪个。
     * 标题行给「label + 键名」，下面两行小字分别给 command 和 option。
     *
     * 拆成三个方法而不是拼一个字符串，是因为要分行、分行不同字号，
     * 拼在一起再拆容易在 label 里带空格时切错。
     */
    private String presetTitle(String key,LuaValue action){
        String label=action.istable()?action.get("label").optjstring(""):"";
        String title=label.trim().isEmpty()?key:(label+"  "+key);
        return title;
    }
    private String presetCommand(LuaValue action){
        return action.istable()?action.get("command").optjstring("").trim():"";
    }
    private String presetOption(LuaValue action){
        return action.istable()?action.get("option").optjstring("").trim():"";
    }
    /**
     * 长按列表条目：三行，标题正常字号，command / option 小字灰色。
     *
     * 用 LinearLayout 而不是 Button 的 setText，是因为 Button 只能一行一段文字；
     * 这里要「第一行 label、第二行 command、第三行 option」且后两行更小。
     * 点击仍然走整块 LinearLayout，点哪一行都算选中。
     */
    private View presetItem(final String presetKey,final LuaValue action,final boolean active,final Runnable onPick){
        Context ctx=getContext();
        LinearLayout box=new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        int padH=dp(12),padV=dp(6);
        box.setPadding(padH,padV,padH,padV);
        box.setMinimumWidth(dp(150));

        // 注意：style.getStyle(...) 返回的是 Style（整组样式），不是 KeyStyle。
        // face(...) 才是取 KeyStyle 的那个（内部 new KeyStyle(style.getStyle(name).getTable())）。
        // 这里两个都要：base 给文字颜色/字号/字体，boxStyle 给 clickable() 要的 Style。
        KeyStyle base=face("key");
        Style boxStyle=style.getStyle("key");
        int mainColor=base.getTextColor();
        // 小字统一取主文字色再降透明度，不另找主题字段——主题不一定定义次要色
        int subColor=(mainColor&0x00FFFFFF)|0x99000000;

        TextView title=new TextView(ctx);
        title.setText(active?presetTitle(presetKey,action)+" ✓":presetTitle(presetKey,action));
        title.setTextColor(mainColor);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP,Math.max(11,Math.min(28,base.getTextSize()*0.72f)));
        title.setTypeface(base.getFont());
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setIncludeFontPadding(false);
        box.addView(title,new LinearLayout.LayoutParams(-1,-2));

        String command=presetCommand(action);
        if(!command.isEmpty())box.addView(subLine("command: "+command,base,subColor),subParams(dp(2)));
        String option=presetOption(action);
        if(!option.isEmpty())box.addView(subLine("option: "+option,base,subColor),subParams(dp(1)));
        // 复用 clickable()：它已经把「按下态背景 + 阴影 + 可点/可聚焦」处理好了，
        // 自己再拼一遍 StateListDrawable 容易和按键样式对不上。
        clickable(box,boxStyle,onPick);
        return box;
    }
    /**
     * 三行条目渲染失败时的兜底：单行 Button。
     *
     * 这就是 265 版用的写法（用户实测能正常弹出），
     * 只用 Button + setText，不碰 KeyStyle 的字号/字体/背景，
     * 因此不会再因为主题里某个字段缺值而抛异常。
     * 样式略朴素，但「列表能出来」比「好看但出不来」重要。
     */
    private View fallbackItem(Context ctx,final String presetKey,LuaValue action,final Runnable onPick){
        android.widget.Button item=new android.widget.Button(ctx);
        String label=presetLabel(action);
        item.setText(label==null||label.isEmpty()?presetKey:label);
        item.setAllCaps(false);
        item.setSingleLine(true);
        item.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);
        item.setOnClickListener(v->onPick.run());
        return item;
    }
    /** 条目里的小字行：command / option 专用，比标题小一半左右，颜色已降透明度。 */
    private TextView subLine(String value,KeyStyle base,int color){
        TextView line=new TextView(getContext());
        line.setText(value);
        line.setTextColor(color);
        line.setTextSize(TypedValue.COMPLEX_UNIT_DIP,Math.max(9,Math.min(18,base.getTextSize()*0.42f)));
        line.setTypeface(base.getFont());
        line.setSingleLine(true);
        line.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        line.setIncludeFontPadding(false);
        return line;
    }
    private LinearLayout.LayoutParams subParams(int topMargin){
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.topMargin=topMargin;
        return lp;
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
     * 这一项能不能当按钮的点击行为用：**只收 command 是 lua 脚本的项**。
     *
     * command 里混着两类完全不同的东西：
     *   - 内建指令：date / run / filter / deploy / sync / gpt / web_search …
     *   - Lua 脚本：nongli.lua 这类，由脚本目录里的文件执行
     *
     * 这个列表的语义是「按钮的点击行为」，要的是后者。内建指令大多是带
     * option 参数的工具（Filter_h 的 option="h"、Date 的 option="yyyy-MM-dd"），
     * 拿来当剪贴板按钮的点击行为没有意义，铺满列表反而挑不到想要的脚本。
     *
     * 只认 .lua 后缀，与主题里 command="nongli.lua" 的写法一致。
     */
    private boolean presetRunnable(LuaValue action){
        if(!action.istable())return false;
        String command=action.get("command").optjstring("").trim();
        return command.endsWith(".lua");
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
     * 长按按钮：从 preset_keys 里挑一个可执行项来替换点击行为。
     * 只列 command 为 .lua 的项。项数多时按列铺开
     * （每列个数按屏幕可用高度算，见 PER_COLUMN），避免一长条竖列表要滑半天。
     */
    private void chooseButtonPreset(String slot){
        final Context ctx=getContext();
        final java.util.List<String> keys=new java.util.ArrayList<>();
        final java.util.List<LuaValue> actions=new java.util.ArrayList<>();
        try{collectPresetScripts(keys,actions,new java.util.LinkedHashSet<>());}
        catch(Throwable error){Toast.makeText(ctx,"读取 preset_keys 失败："+error,Toast.LENGTH_LONG).show();return;}
        if(keys.isEmpty()){
            // 三种空法要分开报，否则永远不知道卡在哪一步：
            //   ① presetKeys 整张表是空的 -> 主题没加载出来
            //   ② 表有项但没有 .lua    -> 主题里确实没写脚本项
            //   ③ 有 .lua 项却被过滤    -> 过滤条件写错了
            LuaValue table=presetTable();
            String why;
            if(!hasEntries(table))why="preset_keys 为空（主题可能尚未加载完成，请重新打开菜单）";
            else{
                int total=0,scripts=0;
                for(LuaValue name:table.checktable().keys()){
                    LuaValue action=table.rawget(name);
                    if(!action.istable())continue;
                    total++;
                    if(action.get("command").optjstring("").trim().endsWith(".lua"))scripts++;
                }
                why=scripts>0
                    ? "收集脚本异常：preset_keys 有 "+total+" 项、其中 "+scripts+" 个 .lua，但一个都没收进来"
                    : "preset_keys 有 "+total+" 项，但没有 command 以 .lua 结尾的项";
            }
            Toast.makeText(ctx,why,Toast.LENGTH_LONG).show();
            return;
        }
        // 按显示名排序，找起来更快
        Integer[] order=new Integer[keys.size()];
        for(int i=0;i<order.length;i++)order[i]=i;
        java.util.Arrays.sort(order,(a,b)->presetLabel(actions.get(a)).compareTo(presetLabel(actions.get(b))));
        // 条目现在是三行（标题 + command + option），比原来的单行 Button 高不少。
        // 固定 8 个一列会超出屏幕，按可用高度算一列能放几个。
        int itemHeight=dp(56);
        int availHeight=(int)(getResources().getDisplayMetrics().heightPixels*0.55f);
        final int PER_COLUMN=Math.max(3,availHeight/Math.max(1,itemHeight));
        int columns=(keys.size()+PER_COLUMN-1)/PER_COLUMN;
        final android.widget.HorizontalScrollView hScroll=new android.widget.HorizontalScrollView(ctx);
        hScroll.setHorizontalScrollBarEnabled(columns>3);
        android.widget.LinearLayout grid=new android.widget.LinearLayout(ctx);
        grid.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        String current=Function.loadString(ctx,buttonPref(slot),"");
        current=current==null?"":current.trim();
        final AlertDialog[] dialogRef={null};    // 点条目后要关自己，先留个引用
        final android.widget.LinearLayout[] columnRef={null};
        for(int n=0;n<order.length;n++){
            if(n%PER_COLUMN==0){
                columnRef[0]=new android.widget.LinearLayout(ctx);
                columnRef[0].setOrientation(android.widget.LinearLayout.VERTICAL);
                // 三行条目需要比单行 Button 更宽，否则 command/option 一起被截断。
                // 设最小宽度而不是固定宽度：内容短时列不会白占地方，长时可以横向滚动。
                columnRef[0].setMinimumWidth(dp(200));
                grid.addView(columnRef[0],new android.widget.LinearLayout.LayoutParams(-2,-2));
            }
            final String presetKey=keys.get(order[n]);
            final LuaValue action=actions.get(order[n]);
            final boolean active=presetKey.equals(current);
            // 三行条目：标题 + command 小字 + option 小字。
            // 分行显示而不是挤一行，是因为 command/option 往往很长
            // （option 里常有 URL 或 yyyy-MM-dd 这种格式串），
            // 一行放不下只能截断，就失去显示它们的意义了。
            final Runnable onPick=()->{
                Function.saveString(ctx,buttonPref(slot),presetKey);
                if(dialogRef[0]!=null)dialogRef[0].dismiss();
                Toast.makeText(ctx,"已将点击改为 "+presetKey,Toast.LENGTH_SHORT).show();
                fingerprint="";refresh();
            };
            // 条目渲染必须自带兜底：showListDialog() 会 catch 掉 dialog.show() 的异常，
            // 只要构造 View 时抛一次，整个对话框就静默失败——表现正是「长按毫无反应」。
            // 这里退化成 265 版那种单行 Button（已验证可用），至少列表还能出来。
            View item;
            try{item=presetItem(presetKey,action,active,onPick);}
            catch(Throwable error){item=fallbackItem(ctx,presetKey,action,onPick);}
            columnRef[0].addView(item,new android.widget.LinearLayout.LayoutParams(-1,-2));
        }
        hScroll.addView(grid,new android.widget.HorizontalScrollView.LayoutParams(-2,-2));
        int pad=Math.round(12*ctx.getResources().getDisplayMetrics().density);
        hScroll.setPadding(pad,pad/2,pad,0);
        // 超过一屏高就纵向滚动，别把弹窗顶出屏幕
        android.widget.ScrollView vScroll=new android.widget.ScrollView(ctx);
        vScroll.addView(hScroll,new android.widget.ScrollView.LayoutParams(-2,-2));
        // 建窗 + 显示整体兜住：showListDialog() 会把 dialog.show() 的异常吞掉，
        // 建窗阶段抛错则完全不经过它，同样表现为「按了没反应」。
        // 这里把真实原因报出来，真机再出问题至少知道卡在哪一步。
        try{
            AlertDialog dialog=new AlertDialog.Builder(ctx,ThemeManager.getDialogTheme())
                .setTitle("长按设置 · "+buttonSlotName(slot))
                .setView(vScroll)
                .setPositiveButton("恢复默认",(d,which)->{
                    Function.saveString(ctx,buttonPref(slot),"");
                    Toast.makeText(ctx,"已恢复默认按钮",Toast.LENGTH_SHORT).show();
                    fingerprint="";refresh();
                })
                .setNegativeButton("取消",null)
                .create();
            dialogRef[0]=dialog;      // 点条目后要 dismiss 自己
            service.showListDialog(dialog);
        }catch(Throwable error){
            Toast.makeText(ctx,"长按弹窗失败："+error,Toast.LENGTH_LONG).show();
        }
    }
    private void row(View view,int height){LayoutParams lp=new LayoutParams(-1,height);lp.bottomMargin=dimension(style,"spacing",8,0,32);body.addView(view,lp);}
}
