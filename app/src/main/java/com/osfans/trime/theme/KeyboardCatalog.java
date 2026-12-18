package com.osfans.trime.theme;

import com.osfans.trime.editor.LuaPatchManager;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.luaj.Globals;
import org.luaj.LuaValue;
import org.luaj.lib.ResourceFinder;
import org.luaj.lib.jse.JsePlatform;

/** Theme keyboards that explicitly allow becoming a locked/default keyboard. */
public final class KeyboardCatalog {
    public static final class Item {
        public final String id, name;
        Item(String id, String name) { this.id = id; this.name = name; }
        public String title() { return name.equals(id) ? id : name + " (" + id + ")"; }
    }
    private static final class Cached {
        final String version; final Item item;
        Cached(String version, Item item) { this.version = version; this.item = item; }
    }
    private static final Map<String, Cached> CACHE = new LinkedHashMap<String, Cached>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Cached> entry) { return size() > 128; }
    };
    private KeyboardCatalog() {}

    // ── 元数据静态读取 ────────────────────────────────────────────────────
    // 键盘脚本的 name / lock 都是文件顶层的字面量赋值，直接读源码就能拿到。
    // 旧实现为了取这两个字段，用 JsePlatform.standardGlobals() 把整份脚本执行一遍：
    // 打开「默认键盘」设置界面时 read(theme) 会把主题下每个 keyboards/*.lua 全跑一次，
    // 脚本里「初始化后挂上去」的运行时行为会落到正在用的输入法上——打开一次默认键盘，
    // 按键就只剩点击、滑动全部失效；脚本碰 Key/KEY 之类还会触发 Key.<clinit> 崩溃。
    // 现在纯文本解析，绝不执行脚本。
    private static final String DYNAMIC = "\u0000dynamic";
    private static final Pattern NAME = Pattern.compile("^name\\s*=\\s*([\"'])(.*?)\\1\\s*$");
    private static final Pattern LOCK = Pattern.compile("^lock\\s*=\\s*(true|false)\\s*$");
    private static final Pattern REQUIRE = Pattern.compile(
            "require\\s*\\(?\\s*(?:\"([^\"]*)\"|'([^']*)'|\\[\\[([\\s\\S]*?)\\]\\])");

    private static final class Meta {
        String name;
        String lock;          // null=没写；DYNAMIC=写了但不是 true/false 字面量
        final List<String> requires = new ArrayList<>();
    }

    private static String readText(File file) {
        try (InputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int n;
            while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception | Error e) {
            return null;
        }
    }

    /** `[` + n 个 `=` + `[` 的层级；不是长括号开头返回 -1 */
    private static int longBracketLevel(String src, int from) {
        if (from >= src.length() || src.charAt(from) != '[') return -1;
        int j = from + 1, level = 0;
        while (j < src.length() && src.charAt(j) == '=') { level++; j++; }
        return j < src.length() && src.charAt(j) == '[' ? level : -1;
    }

    /** 长括号结束位置（`]` + n 个 `=` + `]` 之后）；没有结束符就吃到文件尾 */
    private static int longBracketEnd(String src, int level, int from) {
        StringBuilder close = new StringBuilder("]");
        for (int i = 0; i < level; i++) close.append('=');
        close.append(']');
        int idx = src.indexOf(close.toString(), from + level + 2);
        return idx < 0 ? src.length() : idx + close.length();
    }

    /** 去掉整份脚本的注释（行注释 + 块注释），字符串与长字符串原样保留，换行数不变。 */
    private static String stripLuaComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '-' && i + 1 < n && src.charAt(i + 1) == '-') {
                int level = longBracketLevel(src, i + 2);
                if (level >= 0) {                                  // --[[ 块注释
                    int end = longBracketEnd(src, level, i + 2);
                    for (int j = i; j < end; j++) if (src.charAt(j) == '\n') out.append('\n');
                    i = end;
                    continue;
                }
                int e = src.indexOf('\n', i);                      // -- 行注释
                i = e < 0 ? n : e;
                continue;
            }
            if (c == '"' || c == '\'') {                            // 普通字符串
                int j = i + 1;
                while (j < n) {
                    char d = src.charAt(j);
                    if (d == '\\') { j += 2; continue; }
                    if (d == c || d == '\n') { j++; break; }
                    j++;
                }
                if (j > n) j = n;
                out.append(src, i, j);
                i = j;
                continue;
            }
            if (c == '[') {                                         // 长字符串不参与注释判断
                int level = longBracketLevel(src, i);
                if (level >= 0) {
                    int end = longBracketEnd(src, level, i);
                    out.append(src, i, end);
                    i = end;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /**
     * 把字符串内容抹成空格，保留引号与换行，行数不变。
     * 用于大括号配对：`name = "a{b}"`、`desc = [[ { ]]` 里的括号不能算层级。
     */
    private static String blankStrings(String code) {
        StringBuilder out = new StringBuilder(code.length());
        int i = 0, n = code.length();
        while (i < n) {
            char c = code.charAt(i);
            if (c == '"' || c == '\'') {
                out.append(c);
                int j = i + 1;
                while (j < n) {
                    char d = code.charAt(j);
                    if (d == '\\') { out.append("  "); j += 2; continue; }
                    if (d == c || d == '\n') break;
                    out.append(' ');
                    j++;
                }
                i = j;
                continue;
            }
            if (c == '[') {                                   // 长字符串 [[...]] / [==[...]==]
                int level = longBracketLevel(code, i);
                if (level >= 0) {
                    int end = longBracketEnd(code, level, i);
                    int open = level + 2;                     // [[ 或 [==[
                    out.append(code, i, i + open);
                    for (int j = i + open; j < end; j++) {
                        char d = code.charAt(j);
                        out.append(d == '\n' ? '\n' : ' ');
                    }
                    i = end;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** 解析一份脚本的顶层 name / lock，并收集 require 目标（注释已先行剥离）。 */
    private static Meta scan(String text) {
        if (text == null) return null;
        String code = stripLuaComments(text);
        String shape = blankStrings(code);
        String[] lines = code.split("\r?\n", -1);
        String[] marks = shape.split("\r?\n", -1);
        Meta meta = new Meta();
        int depth = 0;
        for (int ln = 0; ln < lines.length; ln++) {
            String line = lines[ln].trim();
            if (!line.isEmpty() && depth == 0) {
                if (meta.name == null) {
                    Matcher m = NAME.matcher(line);
                    if (m.matches()) meta.name = m.group(2);
                }
                if (meta.lock == null) {
                    Matcher m = LOCK.matcher(line);
                    if (m.matches()) meta.lock = m.group(1);
                    else if (line.startsWith("lock")
                            && (line.length() == 4 || !Character.isLetterOrDigit(line.charAt(4)))
                            && line.indexOf('=') > 0) meta.lock = DYNAMIC;
                }
            }
            String bare = ln < marks.length ? marks[ln] : "";
            for (int i = 0; i < bare.length(); i++) {
                char c = bare.charAt(i);
                if (c == '{') depth++;
                else if (c == '}' && depth > 0) depth--;
            }
        }
        Matcher m = REQUIRE.matcher(code);
        while (m.find()) {
            String arg = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            if (arg != null && !arg.trim().isEmpty()) meta.requires.add(arg.trim());
        }
        return meta;
    }

    /** require 里的名字 → 实际文件；兼容 "x"、"x.lua"、"keyboards/x" 三种写法 */
    private static File resolveKeyboardFile(File dir, String name) {
        if (name == null || name.isEmpty()) return null;
        String[] candidates = name.endsWith(".lua") ? new String[]{name} : new String[]{name, name + ".lua"};
        for (String c : candidates) {
            File f = new File(c);
            if (f.isAbsolute()) { if (f.isFile()) return f; continue; }
            f = new File(dir, c);
            if (f.isFile()) return f;
            if (c.startsWith("keyboards/")) {
                f = new File(dir, c.substring("keyboards/".length()));
                if (f.isFile()) return f;
            }
        }
        return null;
    }

    /**
     * 读一个键盘脚本的 name / lock，并跟着 require 一路往下找。
     * 键盘之间常复用：某个键盘只写「在 qwerty36 基础上改几个键」，name / lock
     * 留在被 require 的文件里。这里按文本跟进 require 链，缺什么补什么，
     * 自己显式写了的以自己为准。
     */
    private static Meta readMeta(File file, File dir, Set<String> seen, int depth) {
        if (file == null || depth > 6) return null;
        String key;
        try { key = file.getCanonicalPath(); } catch (Exception e) { key = file.getAbsolutePath(); }
        if (!seen.add(key)) return null;  // require 成环
        Meta meta = scan(readText(file));
        if (meta == null) return depth == 0 ? null : new Meta();
        for (String r : meta.requires) {
            if (meta.name != null && meta.lock != null) break;
            Meta parent = readMeta(resolveKeyboardFile(dir, r), dir, seen, depth + 1);
            if (parent == null) continue;
            if (meta.name == null) meta.name = parent.name;
            if (meta.lock == null) meta.lock = parent.lock;
        }
        return meta;
    }

    /** 只有 lock 写成非字面量表达式（lock = isLocked()）才真正执行；正常键盘不跑 Lua。 */
    private static Item execute(File theme, File file, String id) {
        try {
            Globals globals = JsePlatform.standardGlobals();
            globals.finder = new ResourceFinder() {
                @Override public InputStream findResource(String name) {
                    try { File resource = new File(name); if (!resource.isAbsolute()) resource = new File(theme, "keyboards/" + name); return new FileInputStream(resource); }
                    catch (IOException e) { return null; }
                }
                @Override public String findFile(String name) { File resource = new File(name); return resource.isAbsolute() ? name : new File(theme, "keyboards/" + name).getAbsolutePath(); }
            };
            try (InputStream in = new FileInputStream(file)) { globals.load(in, "@" + file.getAbsolutePath(), "bt", globals).call(); }
            LuaPatchManager.applyFile(globals, globals, file);
            if (!globals.get("lock").toboolean()) return null;
            String name = globals.get("name").optjstring(id);
            return new Item(id, name.trim().isEmpty() ? id : name);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Item inspect(File theme, File file, File patch, String id) {
        Meta meta = readMeta(file, new File(theme, "keyboards"), new HashSet<String>(), 0);
        if (meta == null) return null;
        String name = meta.name, lock = meta.lock;
        if (patch.isFile()) {
            Meta sidecar = scan(readText(patch)); // 补丁可能改写 name / lock，按执行顺序覆盖
            if (sidecar != null) {
                if (sidecar.name != null) name = sidecar.name;
                if (sidecar.lock != null) lock = sidecar.lock;
            }
        }
        if (DYNAMIC.equals(lock)) return execute(theme, file, id);
        if (!"true".equals(lock)) return null;
        String title = name == null ? "" : name.trim();
        return new Item(id, title.isEmpty() ? id : title);
    }

    private static synchronized Item read(File theme, String id) {
        if (!SchemaKeyboardConfig.validId(id)) return null;
        File file = new File(theme, "keyboards/" + id + ".lua"), patch = LuaPatchManager.file(file);
        if (!file.isFile()) return null;
        String key = file.getAbsolutePath(), version = file.lastModified() + ":" + file.length() + ":" + patch.lastModified() + ":" + patch.length();
        Cached cached = CACHE.get(key);
        if (cached != null && cached.version.equals(version)) return cached.item;
        Item item = null;
        try {
            if (!new File(theme.getCanonicalFile(), "keyboards/" + id + ".lua").equals(file.getCanonicalFile())) return null;
            item = inspect(theme, file, patch, id);
        } catch (Exception ignored) { /* Invalid keyboards are not selectable. */ }
        CACHE.put(key, new Cached(version, item));
        return item;
    }
    public static boolean isLockable(File theme, String id) { return read(theme, id) != null; }
    public static List<Item> read(File theme) {
        List<Item> result = new ArrayList<>();
        File[] files = new File(theme, "keyboards").listFiles((dir, name) -> name.endsWith(".lua") && !LuaPatchManager.isPatch(name));
        if (files != null) for (File file : files) {
            Item item = read(theme, file.getName().substring(0, file.getName().length() - 4));
            if (item != null) result.add(item);
        }
        Collator order = Collator.getInstance();
        result.sort((a, b) -> { int c = order.compare(a.name, b.name); return c == 0 ? a.id.compareTo(b.id) : c; });
        return Collections.unmodifiableList(result);
    }
}
