--[[
=====================================================================
 WebDAV同步 — 工具脚本（独立 Activity）
 版本：r27.171（修 librime 通讯等待基线判定；同步完成后方案偏好丢失需配套 27 号补丁）
=====================================================================
【加载报 NPE 的根因 r27.161】
  · 现象：打开工具时直接失败
      org.luaj.LuaError: load /……/main.lua: java.lang.NullPointerException
    既没有行号也没有语法提示，很容易误认为是文件损坏或权限问题。
  · 真因：Lua 规定「同一个函数最多 200 个局部变量」。本脚本是单文件工具，
    顶层每个 local 在整个 chunk 内都算活跃，原来已堆到 145 个；
    设置弹窗、流程列表这类控件很多的函数再叠加自己的 local，就顶破 200。
  · 为什么报的是 NPE：Trime 的 LuaJ++ 在报「local variables 超限」时，
    内部访问了一个没赋值的字段，先抛 NullPointerException，把真实错误吞掉了。
  · 修法：顶层零散变量统一收进一张表 K（只占 1 个 local）；
    设置弹窗、流程列表的控件引用收进局部表 V。现在峰值 161，留出余量。
  · 以后加功能时注意：不要再在文件顶层大量新增 local；控件多的函数尽量用表装。
=====================================================================
【文件比对 r27.160】
  · 上传、下载前先比对：内容没变就跳过，不再每次全量重传/重下。
  · 依据三样：远端 PROPFIND 的 getcontentlength / getlastmodified，本地 size/mtime，
    以及一份「上次同步记录」（remotePath → 上次的本地/远端大小与时间）。
  · 为什么需要同步记录：不少 WebDAV 服务端会把文件 mtime 改成「上传时刻」，
    只比时间会把刚传过的文件判成「远端更新」，于是每次都重传。记录能兜住这种情况：
    本地没动 + 远端大小仍是上次那份 → 判定未变。
  · 判定偏保守：只有明确「未变」才跳过；远端属性拿不到、服务端不支持 PROPFIND
    时一律照常传输，绝不少传。上传方向只认同步记录（首次同步会全量上传一遍建立记录，
    第二次起才跳过），因为服务端把 mtime 改成上传时刻后，单看时间无法判断本地是否改过。
  · 目录同步会先取一份远端索引（优先 Depth:infinity，失败回退逐层 Depth:1），
    然后在遍历本地文件时逐个比对；单文件用 PROPFIND Depth:0 查属性。
  · 进度/日志会写「＝ 未变，跳过 xxx」和「已上传 N 个，跳过 M 个未变」。
  · 设置里可关闭：「跳过未变文件（按大小+修改时间比对）」；关闭后恢复全量传输。
  · 说明：比对是「大小+时间」启发式，不是逐字节 SHA。大小相同、时间又被服务端
    改成一致的两个不同文件无法识别——WebDAV 没有低成本的内容摘要接口。
=====================================================================
【librime 交互等待 r27.171】
  · 症状：librime 那边已经回传了结果（超时提示里「当前=」就是收到的值），
    这一步仍然判「超时」。
  · 真因：基线读得太晚，而且最常见的用法被短路了。
      1) 原来在等待开始时才读 initVal —— 触发若在上一个流程块里、或 librime
         回传极快，读到的基线本身就已经是结果值，之后轮询都「没变化」。
      2) r27.166 引入了「流程起点快照」K.RUN_BASE 来修 (1)，但同一次改动里加了
         两个副作用：写入成功后把该键的快照删掉；判定时又用 watchKey ~= k 短路。
         于是「监视键留空 = 监视本块刚写的键」这个最常用、也最需要基线的场景，
         永远拿不到快照 → 退回现读 → (1) 原样复发。
  · 修法：
    1) 本块成功写入 k 后，把 K.RUN_BASE[k] 改写成「刚写入的那个值」（不再删除）。
       写入这一步确定知道值是什么，用写入值当基线就完全不依赖读取时机；
       而写入动作本身不会让值偏离自己，也不会像旧值基线那样秒判成功。
    2) 去掉 watchKey ~= k 短路 —— 监视本块刚写的键同样走快照。
       只有在完全没有快照时（单步运行未预采）才退回 readVal()。
    3) 比较统一去首尾空白（librime 回传常带换行/空格，逐字比较会误判没收到）。
    4) 收尾再读一次也参与判定（原来只在填了「期望值」时才用收尾值）。
  · 超时提示同时给出「基线=…，当前=…」，一眼能看出是没收到还是收到了没识别。
  · 结果值每次相同（如固定回 "ok"）时，请直接填「期望值」——绝对比较，与到达时机无关。
=====================================================================
=====================================================================
【同步“完成”判定 r27.169】
  · 结论先行：syncRimeUserData() 返回 true ≠ 同步完成，它只表示「维护线程已起」。
  · 证据链（librime 源码）：
      RimeSyncUserData()
        → Deployer::StartMaintenance() = StartWork(true)
        → work_ = std::async(std::launch::async, [this]{ Run(); });
          return work_.valid();          ← 返回 true 时只是 future 有效
      Deployer::IsMaintenanceMode() = maintenance_mode_ && IsWorking()
      IsWorking() = work_.wait_for(0ms) != ready
    也就是说返回 true 那一刻，同步多半连文件都还没开始拷。
  · 旧版（r27.168）的临时做法是「固定等 20s」：等久了拖慢流程，等短了下一步
    （读 property / 上传）撞在维护期上必然失败——维护期间 native session() 恒返回 0。
  · 现在改为轮询引擎维护状态：Java queryMaintenanceState() → native
    is_maintenance_mode() → Deployer::IsMaintenanceMode()。只有它返回 IDLE(0)
    才算真完成；BUSY(1) 继续等；UNKNOWN(-1) 说明 .so 是旧的（UnsatisfiedLinkError），
    退回固定等待并在日志里写明——绝不能把 -1 当「已完成」。
  · 节点可配 syncTimeout（秒，默认 120）：到点仍在维护不算失败，只如实标注
    「同步仍在进行」——同步常常只是拷贝慢，硬判失败会误导。
=====================================================================
=====================================================================
【同步后方案偏好丢失 r27.170】
  · 症状：用工具跑完同步，当前输入方案被换掉（偏好丢了）。
  · 真因（Java 侧，27 号补丁）：保存方案的时机写在了启动同步之后。
      native 的 sync() 第一件事 session_.reset()，之后 synchronizing_ 为真、
      session() 恒返回 0 —— 此时 getCurrentRimeSchema() 只能拿到空串。
      而判空是 !schema.startsWith(".")，空串能通过 → selectRimeSchema("")
      等于主动把当前方案清空。ascii_mode 同理被读成 false。
  · 修法：采集提前到 syncRimeUserDataForOperation() 之前；判空改成
      空串 / 纯空白 / . 开头一律不选。实例路径本来就是同步前采集的，对齐它即可。
  · 说明：本脚本侧无需改动。这条纯粹是补丁里的时序问题。
=====================================================================
【安装】
  rime/tools/webdav-sync/init.lua
  rime/tools/webdav-sync/main.lua
  manifest.txt 增加一行：webdav-sync|WebDAV同步
  入口：输入法设置界面 → 工具 → WebDAV同步

【界面】
  顶部：▶执行 / WebDAV设置 / 流程列表 / 返回
  左栏：功能块（下载/上传/librime交互/同步/复制文件/部署/主题应用/方案应用/函数块），
        点开编辑 →【加入流程】→ 追加到右侧流程树；同一块可反复多次加入
  右栏：流程树（从上到下依次执行，点节点即编辑；右侧图标 ▶单步运行/↑上移/↓下移/✕删除）；
        ▶ 只运行该一步（不影响整条流程、不回写流程列表）；
        执行时自动切换为逐步进度显示，结束可点【返回流程树】
【流程持久化模型】
  首次打开=默认流程；对流程的每次编辑（增/删/改/排序）实时改"当前工作区"并落盘 flow，
  这些都是修改"当前流程"，不会新增流程条目。
  整条流程【执行成功】后，才把工作区内容回写到当前流程（流程列表同名项）；不会新建流程。
  只有流程列表里的【保存当前为新流程】才会新增一条命名流程。
  在流程列表点选某流程→下次启动打开的就是它（选中即设为当前并落盘）。
  默认流程可修改并持久化；删除当前流程会自动切回默认流程，避免下次执行又把它重建。
  提示栏：紧跟流程树/进度内容下方（间距固定），高度随文字自适应（多行完整显示），
        右栏整体滚动；所有操作反馈只显示在这里（不弹 Toast）
  主题应用弹窗列出已有主题供点选；方案应用弹窗列出当前可用方案供点选（也可手动填写）
  方案列表：① TrimeService 实例方法 enabledSchemata()/selectedSchemata()（走 withRimeContext 自动起引擎）
        → ② static native getSelectedRimeSchemaList()/getRimeSchemaList()
        → ③ 文件扫描：优先只列已勾选集合（default.yaml/default.custom.yaml 的 schema_list），读不到再列全部。
        r27.154 修复"获取已选择方案"：此前实例方法写了没调用、native 在独立工具里引擎未初始化返回空、
        文件扫描又列了全部方案而非已勾选；且 schemaItemsToPairs 误用冒号调 Java getter 导致 id 全空被跳过。
        已去掉方案组选择按钮（其它组的方案无法用 selectRimeSchema 切换，列出来无意义）
  目录快捷按钮显示类别名（Rime目录/存储卡/文档/下载/缓存/私有files/同步/Lua/主题），
        点击写入对应符号（~/@sd/@doc/@dl/@cache/@files/@sync/@lua/@themes）
【路径快捷符】所有填路径处可用：~=rime目录  @sd=/sdcard  @doc=Documents
  @dl/@download=下载  @cache=缓存  @files=私有files
  @sync=当前方案组目录(schemas/<组>)下的sync  @lua/@themes=rime子目录；
  / 开头=绝对路径，其它相对路径默认在 rime 目录

【流程块类型】
  下载       从 WebDAV GET 到本地文件（可多个；路径可配置）
  上传       本地文件 PUT 到 WebDAV（可多个；路径可配置）
  librime交互 设置 property / option（键值可配置）；可选"写入后等待变化"：监视 key 的值变化，
        等到期望值或任意变化即继续，超时可选继续/停止（需 09-runtime-property.patch 的 getRimeProperty）
  同步       调 Rime.syncUserData() 同步用户词库（需登录 Rime 同步账号；兼容旧类型名 sync）
  复制文件   本地 → 本地逐条复制（可配置源/目标，用于同步前备份）
  部署       Rime.exitRime + startRime(true) 重新部署方案
  主题应用   重应用当前主题（可填主题名）；主路径 TrimeService.getInstance().setTheme 完整重建（r27.155 起投递到主线程执行，避免子线程调 View 抛异常），失败降级 ThemeManager.setTheme
  方案应用   应用当前方案（可填方案 id）；调 selectRimeSchema 即时切换
  函数块     直接写 Lua 代码执行（默认 pcall 包裹；可设执行后延时毫秒，WD.sleep 主动延时）
【出错策略】每个流程块编辑弹窗底部都有"出错则停止流程（不勾=继续下一步）"复选框：
  勾选→本块失败时中断整条流程，后续步骤标记"未执行"；不勾（默认）→失败也继续下一步。
  与 librime交互 内的"超时则停止"是两层：前者管整条流程，后者只管该块等待超时。

【WebDAV 设置】
  URL 根路径、认证方式（用户名+密码 / 完整 Authorization 头）、
  代理、URL 中文路径转码开关，另有【测试连通性】按钮（先用 GET 探测根 URL，
        不通再回退 PROPFIND；测试结果用临时配置、不落盘）。
  用 HttpURLConnection 实现，无需重编译。
  注意：PROPFIND 必须带合法 XML 请求体；原来声明 application/xml 却写空 body + chunked，
        很多服务器返回 400/411，导致"能同步但测试不通"。
  连通测试只要拿到任何 HTTP 状态码（含 401/403/404）就算服务器可达；异常详情会显示，
  并自动信任自签名 HTTPS 证书（浏览器能访问但 Java 默认握手失败的常见原因）。
  方案列表：native 优先，为空时回退扫描 rime 根+schemas 的 *.schema.yaml（r27.120 的做法）。

【技术约束】
  · 独立工具：activity = LuaActivity，用 activity.setContentView / LuaDialog(activity)。
  · LUA_JAVA_OO=true：Java 方法一律点号 . 调用。
  · 网络在子线程，进度用 activity.runOnUiThread 回主线程刷 UI。
  · 配置存 App 私有 SharedPreferences（webdav_sync_cfg）。
  · 全部写操作严格 pcall；不写任何诊断文件，日志写 logcat。
=====================================================================
]]

import "com.osfans.trime.Config"
import "java.io.File"
import "java.io.FileOutputStream"
import "java.io.FileInputStream"
import "java.net.HttpURLConnection"
import "java.net.URL"
import "java.net.Proxy"
import "java.net.InetSocketAddress"
import "java.io.InputStream"
import "java.io.ByteArrayOutputStream"
import "java.lang.Runnable"
import "java.lang.String"
import "java.nio.charset.StandardCharsets"
import "android.view.*"
import "android.widget.*"
import "android.content.SharedPreferences"
import "android.preference.PreferenceManager"
import "android.graphics.Color"
import "android.util.TypedValue"
import "android.graphics.drawable.GradientDrawable"
import "com.androlua.LuaDialog"
import "android.content.Context"
import "android.view.Display"
import "android.view.WindowManager"
import "android.os.Build"
import "android.util.Log"
import "android.os.Handler"
import "android.os.Looper"

-- 独立工具：activity 即 LuaActivity（全局已注入）；保险起见做一次绑定
if activity == nil then
    pcall(function() activity = luajava.bindClass("com.androlua.LuaActivity") end)
end

--=====================================================================
-- K：顶层共享量的容器
-- 目的：Trime 的 LuaJ++ 沿用 Lua 的「同一函数最多 200 个局部变量」上限，
-- 而这个脚本顶层声明很多（每个 local 在整个 chunk 里都算活跃）。
-- 把顶层零散变量收进一张表，只占 1 个 local，给各函数留足余量。
-- 否则一旦顶到上限，加载时报的是一句没有行号的
--   org.luaj.LuaError: load ...: java.lang.NullPointerException
-- （编译器在报「local variables 超限」时自己先 NPE 了，看不到真实原因）。
--=====================================================================
local K = {}

--=====================================================================
-- ids 表：loadlayout 会把带 id 的 View 填充进来（必须预先定义并传入）
--=====================================================================
K.ids = {}

-- 前向声明：showFlowList / editBlock 定义早于 renderFlow，需先占位，
-- 否则这些函数里的 renderFlow 会解析成全局 nil，调用被 pcall 吞掉 → 加入流程不刷新。
K.renderFlow = nil
local getRimeClass  -- 前向声明：列表工具在 getRimeClass 定义之前引用
local rawHttpRequest  -- 前向声明：通用原始 Socket HTTP 请求（ensureRemoteDir 在定义前引用）

--=====================================================================
-- 配色（跟随系统明暗）
--=====================================================================
K.深色 = false
pcall(function()
    local v = activity.getResources().getConfiguration().uiMode % 64
    K.深色 = (v >= 32 and (v - v % 32) == 32)
end)
if not K.深色 then
    pcall(function() K.深色 = (Config.getStyle() == "dark" or Config.getStyle() == "night") end)
end
local C = {
    pageBg  = K.深色 and 0xFF161B22 or 0xFFF6F8FA,
    cardBg  = K.深色 and 0xFF21262D or 0xFFFFFFFF,
    ink     = K.深色 and 0xFFE6EDF3 or 0xFF1F2328,
    muted   = K.深色 and 0xFF8B949E or 0xFF656D76,
    hint    = K.深色 and 0xFF5A6472 or 0xFFA8B0B8,   -- 输入框提示文字：比 muted 更淡、虚化
    line    = K.深色 and 0xFF30363D or 0xFFD0D7DE,
    accent  = 0xFF2F81F7,
    green   = 0xFF3FB950,
    yellow  = 0xFFD29922,
    red     = 0xFFF85149,
    btnBg   = K.深色 and 0xFF30363D or 0xFFEAEEF3,
    btnInk  = K.深色 and 0xFFE6EDF3 or 0xFF1F2328,
    white   = 0xFFFFFFFF,
    -- 弹窗按钮：与 cardBg 拉开明显对比，界限分明
    dlgBtnBg    = K.深色 and 0xFF484F58 or 0xFFCED4DA,   -- 次按钮：实心灰，明显深/浅于弹窗背景
    dlgBtnInk   = K.深色 and 0xFFFFFFFF or 0xFF1F2328,
    dlgBtnLine  = K.深色 and 0xFF8B949E or 0xFF6C757D,   -- 描边色（加深对比）
    dlgPrimaryBg= 0xFF2F81F7,                            -- 主按钮：蓝底白字
    dlgPrimaryInk = 0xFFFFFFFF,
}
-- 流程块配色
K.BLOCK_COLOR = {
    ["下载"]       = 0xFF2F81F7,
    ["上传"]       = 0xFF3FB950,
    ["librime交互"]= 0xFFA371F7,
    ["同步"]       = 0xFFD29922,
    ["复制文件"]   = 0xFF56D4DD,
    ["部署"]       = 0xFFF85149,
    ["主题应用"]   = 0xFFDB61A2,
    ["方案应用"]   = 0xFF58A6FF,
    ["函数块"]     = 0xFFBC8CFF,
}
K.BLOCK_LIST = { "下载", "上传", "librime交互", "同步", "复制文件", "部署",
                     "主题应用", "方案应用", "函数块" }

local function dp(v)
    return math.floor(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
        activity.getResources().getDisplayMetrics()) + 0.5)
end

local function dataDir()
    local d = nil
    pcall(function() d = Config.getDataDir() end)
    if d == nil or d == "" then d = "/sdcard/Documents/rime" end
    return d
end

-- 当前方案组：Config.getGroup()（内部读 SharedPreferences 的 select_schema_group，默认 default）
local function currentGroup()
    local g = nil
    pcall(function()
        local C = luajava.bindClass("com.osfans.trime.Config")
        if C and C.getGroup then g = tostring(C.getGroup()) end
    end)
    if g == nil or g == "" then g = "default" end
    return g
end

-- 当前方案组的 librime 用户数据目录 = dataDir()/schemas/<当前方案组>
-- 依据：Rime.startRime() 里 user_data_dir = DataManager.getUserDataDir()
--       = new File(Config.getUserDataDir()) = dataDir()/schemas/<getGroup()>
local function userDataDir()
    local d = nil
    pcall(function()
        local C = luajava.bindClass("com.osfans.trime.Config")
        if C and C.getUserDataDir then d = tostring(C.getUserDataDir()) end
    end)
    if d == nil or d == "" then d = dataDir() .. "/schemas/" .. currentGroup() end
    return d
end

--=====================================================================
-- 路径快捷符号：填路径处可写简写，执行/保存时统一展开为真实路径
--   ~ / ~/xxx          rime 数据目录（dataDir）
--   @sd                /sdcard
--   @doc               /sdcard/Documents
--   @dl / @download    /sdcard/Download
--   @cache             应用缓存目录
--   @files             应用私有 files 目录
--   @sync/@lua/@themes rime 目录下的对应子目录
--   / 开头             绝对路径，原样
--   其它相对路径        默认当作 rime 目录下的相对路径
--=====================================================================
local function expandPath(p)
    p = tostring(p or ""):match("^%s*(.-)%s*$") or ""
    if p == "" then return "" end
    local dd = dataDir()
    if p == "~" then return dd end
    if p:sub(1, 2) == "~/" then return dd .. "/" .. p:sub(3) end
    if p:sub(1, 1) == "/" then return p end
    local roots = {
        ["@sd"] = "/sdcard",
        ["@doc"] = "/sdcard/Documents",
        ["@dl"] = "/sdcard/Download",
        ["@download"] = "/sdcard/Download",
        -- 当前方案组的 sync 目录：librime 的 sync_dir 挂在 user_data_dir 下
        -- （user_data_dir = dataDir()/schemas/<当前方案组>），不是 rime 根目录的 sync
        ["@sync"] = userDataDir() .. "/sync",
        ["@lua"] = dd .. "/lua",
        ["@themes"] = dd .. "/themes",
    }
    for k, root in pairs(roots) do
        if p == k then return root end
        if p:sub(1, #k + 1) == k .. "/" then return root .. "/" .. p:sub(#k + 2) end
    end
    local head, rest = p:match("^(@[%w_]+)(/.*)?$")
    if head == "@cache" or head == "@files" then
        local base = nil
        pcall(function()
            base = head == "@cache" and tostring(activity.getCacheDir()) or tostring(activity.getFilesDir())
        end)
        if base and base ~= "" then return base .. (rest or "") end
    end
    return dd .. "/" .. p
end

--=====================================================================
-- 配置存储（App 私有 SharedPreferences）
--=====================================================================
K.SP_NAME = "webdav_sync_cfg"
local function getSP()
    local sp = nil
    pcall(function()
        if activity.getSharedPreferences ~= nil then
            sp = activity.getSharedPreferences(K.SP_NAME, 0)
        else
            sp = PreferenceManager.getDefaultSharedPreferences(activity)
        end
    end)
    return sp
end
local function cfgGet(key, def)
    local v = nil
    pcall(function()
        local sp = getSP()
        if sp ~= nil then v = sp.getString(tostring(key), nil) end
    end)
    if v == nil or v == "" then return def or "" end
    return tostring(v)
end
local function cfgSet(key, val)
    pcall(function()
        local sp = getSP()
        if sp ~= nil then sp.edit().putString(tostring(key), tostring(val or "")).commit() end
    end)
end

-- 默认 WebDAV 配置
local function defaultCfg()
    return {
        url      = cfgGet("url", ""),
        authMode = cfgGet("authMode", "basic"),   -- basic / header
        user     = cfgGet("user", ""),
        pass     = cfgGet("pass", ""),
        authRaw  = cfgGet("authRaw", ""),
        proxy    = cfgGet("proxy", ""),
        encode   = cfgGet("encode", "1") == "1",
        skipUnchanged = cfgGet("skipUnchanged", "1") == "1",   -- r27.160 文件比对
    }
end
K.CFG = defaultCfg()

--=====================================================================
-- 工具：日志 / UI 线程 / Toast
--=====================================================================
K.LOG_TAG = "TrimeService"
K.VERSION = "r27.171"
local function flow(s)
    pcall(function() Log.i(K.LOG_TAG, "[WebDAV同步] " .. tostring(s)) end)
end
local function ui(fn)
    local wrapped = function() pcall(fn) end
    local posted = false
    pcall(function() activity.runOnUiThread(wrapped); posted = true end)
    if not posted then
        pcall(function()
            local r = luajava.createProxy("java.lang.Runnable", { run = wrapped })
            activity.runOnUiThread(r); posted = true
        end)
    end
    if not posted then pcall(wrapped) end
end
-- 所有提示统一写到流程树下方的 tvHint（不再弹 Toast、不再打 TIP 日志）
local function setHint(s)
    ui(function()
        if K.ids and K.ids.tvHint then
            pcall(function()
                K.ids.tvHint.setText(tostring(s))
                K.ids.tvHint.setTextColor(C.accent)
            end)
            -- 长提示自动滚到底部，保证最新内容可见
            pcall(function()
                if K.ids.hintScroll then
                    K.ids.hintScroll.post(function()
                        local tv = K.ids.tvHint
                        if tv then
                            local h = tv.getMeasuredHeight() or 0
                            local vh = K.ids.hintScroll.getHeight() or 0
                            if h > vh then K.ids.hintScroll.scrollTo(0, h - vh) end
                        end
                    end)
                end
            end)
        end
    end)
end
K.showToast = setHint
K.tip = setHint

--=====================================================================
-- 列表工具：主题列表 / 方案列表（供编辑弹窗点选）
--=====================================================================
-- 读文本文件为字符串（UTF-8）
local function readTextFile(path)
    local txt = ""
    pcall(function()
        local f = File(path)
        if not f.exists() then return end
        local fis = FileInputStream(path)
        local bos = ByteArrayOutputStream()
        while true do
            local b = fis.read()
            b = tonumber(b) or tonumber(tostring(b)) or -1
            if b < 0 then break end
            bos.write(b)
        end
        fis.close()
        txt = tostring(String(bos.toByteArray(), StandardCharsets.UTF_8))
    end)
    return txt
end
-- Java String[] → Lua 表
local function javaStrArray(arr)
    local out = {}
    if arr == nil then return out end
    local ok, n = pcall(function() return arr.length end)
    if not ok or type(n) ~= "number" then return out end
    for i = 0, n - 1 do
        local okv, v = pcall(function() return arr[i] end)
        if okv and v ~= nil then out[#out + 1] = tostring(v) end
    end
    return out
end
-- 列目录名（排序）
local function listDirNames(path)
    local out = {}
    pcall(function()
        local dir = File(path)
        if dir.exists() and dir.isDirectory() then
            local files = dir.listFiles()
            if files then
                for i = 0, files.length - 1 do out[#out + 1] = files[i].getName() end
            end
        end
    end)
    table.sort(out)
    return out
end
-- 已有主题列表：Config.getThemes() 优先，回退扫描主题根目录下含 main.lua 的文件夹
local function listThemes()
    local out = {}
    pcall(function() out = javaStrArray(Config.getThemes()) end)
    if #out == 0 then
        local root = nil
        pcall(function() root = Config.getThemeDir() end)
        if root and root ~= "" then
            for _, name in ipairs(listDirNames(tostring(root))) do
                local f = File(tostring(root) .. "/" .. name .. "/main.lua")
                if pcall(function() return f.exists() end) and f.exists() then out[#out + 1] = name end
            end
        end
    end
    table.sort(out)
    return out
end
-- 已勾选（启用）的方案 id 集合。
-- trime 勾选方案可能写在两处（与缩进无关，全局抓 "- schema: xxx" 即可）：
--   default.yaml          顶格 schema_list:
--   default.custom.yaml   patch: 下的 schema_list:（实际勾选常写这里）
-- 纯文件读取，不依赖引擎会话，独立工具脚本里稳定可用。
local function readEnabledSchemaSet(baseDir)
    baseDir = baseDir or dataDir()
    local set = {}
    local function collect(path)
        local txt = readTextFile(path)
        for line in txt:gmatch("[^\r\n]+") do
            local sid = line:match("^%s*%-%s*schema%s*:%s*(.-)%s*$")
            if sid then
                sid = sid:match("^[\"']?(.-)[\"']?%s*$")
                if sid and sid ~= "" then set[sid] = true end
            end
        end
    end
    collect(baseDir .. "/default.yaml")
    collect(baseDir .. "/default.custom.yaml")
    return set
end
-- 扫描所有 *.schema.yaml，建立 方案id → 显示名 映射（读 schema 段的 name:）
local function readSchemaNameMap(baseDir)
    baseDir = baseDir or dataDir()
    local map = {}
    local function scan(dir, depth)
        if depth > 3 then return end
        for _, fname in ipairs(listDirNames(dir)) do
            local p = dir .. "/" .. fname
            local id = fname:match("^(.-)%.schema%.ya?ml$")
            if id then
                local txt = readTextFile(p)
                local name = txt:match("\n%s*name%s*:%s*(.-)\r?\n")
                if name then name = name:match("^[\"']?(.-)[\"']?%s*$") end
                map[id] = name or ""
            else
                local sub = File(p)
                if pcall(function() return sub.isDirectory and sub.isDirectory() end) and sub.isDirectory() then
                    scan(p, depth + 1)
                end
            end
        end
    end
    pcall(function() scan(baseDir, 0) end)
    return map
end
-- 方案组目录列表：dataDir()/schemas/ 下的子目录（= Config.getGroups()）。
-- 优先调 Config.getGroups()，回退扫描目录；当前方案组排首位。
local function listSchemaGroups()
    local out = {}
    pcall(function()
        local C = luajava.bindClass("com.osfans.trime.Config")
        if C and C.getGroups then
            local arr = C.getGroups()
            if arr then
                local n = tonumber(arr.length) or 0
                for i = 0, n - 1 do
                    local g = arr[i]
                    if g then out[#out + 1] = tostring(g) end
                end
            end
        end
    end)
    if #out == 0 then
        local root = dataDir() .. "/schemas"
        for _, name in ipairs(listDirNames(root)) do
            local f = File(root .. "/" .. name)
            if pcall(function() return f.isDirectory and f.isDirectory() end) and f.isDirectory() then
                out[#out + 1] = name
            end
        end
    end
    local cur = nil
    pcall(function()
        local C = luajava.bindClass("com.osfans.trime.Config")
        if C and C.getGroup then cur = tostring(C.getGroup()) end
    end)
    table.sort(out)
    if cur then
        for i, g in ipairs(out) do
            if g == cur then table.remove(out, i); table.insert(out, 1, g); break end
        end
    end
    return out
end
-- 从指定方案组目录读取方案列表（该组的 default.custom.yaml 勾选 + *.schema.yaml 名称）
local function listSchemasInGroup(group)
    local base = dataDir() .. "/schemas/" .. tostring(group or "")
    local out = {}
    local seen = {}
    local function add(id, name)
        if not id or id == "" or id == ".default" or seen[id] then return end
        seen[id] = true
        local nm = (name and name ~= "") and name or ""
        out[#out + 1] = { label = (nm ~= "" and nm or id) .. "（" .. id .. "）", value = id, name = nm }
    end
    local enabled = readEnabledSchemaSet(base)
    local nameMap = readSchemaNameMap(base)
    if next(enabled) == nil then
        for id, nm in pairs(nameMap) do add(id, nm) end
    else
        for sid, _ in pairs(enabled) do add(sid, nameMap[sid] or "") end
    end
    table.sort(out, function(a, b) return a.label < b.label end)
    return out
end
-- SchemaItem[] → {{label=名称（id）, value=id}, ...}
local function schemaItemsToPairs(arr)
    local out = {}
    if arr == nil then return out end
    local n = tonumber(arr.length) or 0
    for i = 0, n - 1 do
        local item = arr[i]
        local id, name = "", ""
        -- 【r27.154】LuaJ 里 Java 实例方法必须用点号调用；冒号会把 item 当第一个参数传给
        -- 无参 getter → 抛异常被 pcall 吞 → id/name 恒为空 → 每项都被跳过，列表看似"拿不到方案"。
        -- 先试标准的点号，兜底再试冒号（兼容个别绑定写法）。
        pcall(function() id = tostring(item.getId() or "") end)
        if id == "" then pcall(function() id = tostring(item:getId() or "") end) end
        pcall(function() name = tostring(item.getName() or "") end)
        if name == "" then pcall(function() name = tostring(item:getName() or "") end) end
        if id ~= "" and id ~= ".default" then
            out[#out + 1] = { label = (name ~= "" and name or id) .. "（" .. id .. "）", value = id, name = name }
        end
    end
    return out
end
-- 获取 Rime 实例：TrimeService.getInstance().getRime()
-- selectedSchemata() 是实例方法，走 withRimeContext → dispatcher.submit → 自动 startRime，
-- 比直接调 static native 可靠（native 在引擎未初始化时返回空）。
local function getRimeInstance()
    local inst = nil
    pcall(function()
        local TS = luajava.bindClass("com.osfans.trime.TrimeService")
        local svc = TS.getInstance()
        if svc then inst = svc.getRime() end
    end)
    return inst
end
-- 调用 Rime 实例上的方案组方法，返回 {{label,value,name},...}（空表表示不可用）
local function rimeSchemataVia(method)
    local out = {}
    pcall(function()
        local rime = getRimeInstance()
        if not rime or not rime[method] then return end
        out = schemaItemsToPairs(rime[method]())
    end)
    return out
end

-- 方案列表：实例方法优先（自动起引擎）→ static native → 文件扫描（只列已勾选）。
-- 【r27.154 修复"获取已选择方案"】
--   旧版首选 static native getSelectedRimeSchemaList()，但独立 LuaActivity 工具里引擎未初始化，
--   native 返回空 → 全靠文件扫描兜底，而兜底又用 readSchemaNameMap 列了"全部方案"不是"已勾选"，
--   于是"获取已选择的方案"看起来完全不行。
--   代码里 r27.127 写的 getRimeInstance()/rimeSchemataVia()（TrimeService 实例方法，内部
--   withRimeContext 会自动 startRime）一直定义了却没人调用——这次接上，作为首选。
-- 顺序：① 实例 enabledSchemata（已勾选）→ ② 实例 selectedSchemata（当前会话）→
--       ③ static getSelectedRimeSchemaList → ④ static getRimeSchemaList → ⑤ 文件扫描(仅已勾选)。
-- 每步结果写 SCHEMA 日志，便于确认真机实际走通哪条。
local function listSchemas(group)
    local out = {}
    local seen = {}
    local function add(id, name)
        if not id or id == "" or id == ".default" or seen[id] then return end
        seen[id] = true
        local nm = (name and name ~= "") and name or ""
        out[#out + 1] = { label = (nm ~= "" and nm or id) .. "（" .. id .. "）", value = id, name = nm }
    end
    local function logStep(tag, n)
        pcall(function() flow("SCHEMA " .. tostring(tag) .. " -> " .. tostring(n)) end)
    end
    -- ①② TrimeService 实例方法：自动 startRime，独立工具里最可靠
    for _, m in ipairs({ "enabledSchemata", "selectedSchemata" }) do
        if #out == 0 then
            local items = rimeSchemataVia(m)
            for _, it in ipairs(items) do add(it.value, it.name) end
            logStep("实例." .. m, #out)
        end
    end
    local RimeCls = getRimeClass()
    -- ③ static native：已勾选
    if #out == 0 then
        pcall(function()
            if RimeCls and RimeCls.getSelectedRimeSchemaList then
                for _, it in ipairs(schemaItemsToPairs(RimeCls.getSelectedRimeSchemaList())) do
                    add(it.value, it.name)
                end
            end
        end)
        logStep("static.getSelectedRimeSchemaList", #out)
    end
    -- ④ static native：当前会话
    if #out == 0 then
        pcall(function()
            if RimeCls and RimeCls.getRimeSchemaList then
                for _, it in ipairs(schemaItemsToPairs(RimeCls.getRimeSchemaList())) do
                    add(it.value, it.name)
                end
            end
        end)
        logStep("static.getRimeSchemaList", #out)
    end
    -- ⑤ 文件扫描兜底：只列"已勾选"集合（与"已选择方案"语义一致），读不到勾选再退而列全部
    if #out == 0 then
        local nameMap = readSchemaNameMap(dataDir())
        local enabled = readEnabledSchemaSet(dataDir())
        if next(enabled) ~= nil then
            for sid, _ in pairs(enabled) do add(sid, nameMap[sid] or "") end
            logStep("文件扫描.已勾选", #out)
        else
            for id, nm in pairs(nameMap) do add(id, nm) end
            logStep("文件扫描.全部(无勾选记录)", #out)
        end
    end
    table.sort(out, function(a, b) return a.label < b.label end)
    return out
end

--=====================================================================
-- 代理解析
--=====================================================================
local function proxyFromCfg(raw)
    raw = tostring(raw or ""):match("^%s*(.-)%s*$") or ""
    if raw == "" or raw == "direct" or raw == "直连" then return nil end
    local socks = raw:match("^socks5?://") ~= nil
    local hostport = raw:gsub("^%a[%w+%.%-]*://", "")
    local host, port = hostport:match("^(.+):(%d+)$")
    if not host or not port then return nil end
    port = tonumber(port)
    if not port then return nil end
    local ok, pr = pcall(function()
        local PT = luajava.bindClass("java.net.Proxy$Type")
        local typ = socks and PT.SOCKS or PT.HTTP
        local addr = luajava.newInstance("java.net.InetSocketAddress", host, port)
        return luajava.newInstance("java.net.Proxy", typ, addr)
    end)
    if ok then return pr end
    return nil
end

--=====================================================================
-- 纯 Lua Base64（Basic 认证头）
--=====================================================================
K.B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
local function b64_encode(data)
    local t, i, n = {}, 1, #data
    while i <= n do
        local a = data:byte(i)
        local b = data:byte(i + 1)
        local c = data:byte(i + 2)
        local v = a * 65536 + (b and b * 256 or 0) + (c or 0)
        local function ch(shift)
            local k = math.floor(v / shift) % 64 + 1
            return K.B64:sub(k, k)
        end
        t[#t + 1] = ch(262144)
        t[#t + 1] = ch(4096)
        t[#t + 1] = b and ch(64) or "="
        t[#t + 1] = c and (K.B64:sub(v % 64 + 1, v % 64 + 1)) or "="
        i = i + 3
    end
    return table.concat(t)
end
local function authHeader()
    if K.CFG.authMode == "header" then
        return K.CFG.authRaw
    end
    if K.CFG.user ~= "" or K.CFG.pass ~= "" then
        return "Basic " .. b64_encode(K.CFG.user .. ":" .. K.CFG.pass)
    end
    return ""
end

--=====================================================================
-- URL 中文路径转码（逐段，保留 scheme://authority）
--=====================================================================
local function encode_segment(seg)
    local out, i, n = {}, 1, #seg
    while i <= n do
        local c = seg:sub(i, i)
        if c == "%" and seg:sub(i + 1, i + 2):match("^%x%x$") then
            out[#out + 1] = seg:sub(i, i + 2); i = i + 3
        elseif c:match("[%w%-%._~]") then
            out[#out + 1] = c; i = i + 1
        else
            out[#out + 1] = string.format("%%%02X", seg:byte(i)); i = i + 1
        end
    end
    return table.concat(out)
end
local function encode_url(raw)
    if not K.CFG.encode then return raw end
    local main, suffix = raw:match("^([^%?#]*)(.*)$")
    if main == nil then main, suffix = raw, "" end
    local scheme, rest = main:match("^(%a[%w+%.%-]*://)(.*)$")
    if scheme == nil then scheme, rest = "", main end
    local authority, path = rest:match("^([^/]*)(/.*)$")
    if authority == nil then return scheme .. rest .. suffix end
    local out = {}
    for seg in path:gmatch("/([^/]*)") do
        out[#out + 1] = "/" .. encode_segment(seg)
    end
    return scheme .. authority .. table.concat(out) .. suffix
end
local function joinUrl(base, path)
    if base == nil or base == "" then return "" end
    if path == nil or path == "" then return base end
    local b = base:gsub("/+$", "")
    if path:sub(1, 1) == "/" then return b .. path end
    return b .. "/" .. path
end

--=====================================================================
-- 进度显示辅助：人类可读文件大小 + 文件名
--=====================================================================
-- 字节数 → 自适应单位（1024 进制）：<1KB 用 B，≥1KB→KB，≥1MB→MB，≥1GB→GB …
local function fmtSize(n)
    n = tonumber(n) or 0
    if n < 0 then n = 0 end
    local units = { "B", "KB", "MB", "GB", "TB" }
    local idx, v = 1, n
    while v >= 1024 and idx < #units do
        v = v / 1024
        idx = idx + 1
    end
    if idx == 1 then return string.format("%dB", math.floor(v)) end
    return string.format("%.1f%s", v, units[idx])
end
-- 取路径里的文件名（兼容 / 和 \）
local function baseName(p)
    return tostring(p or ""):match("([^/\\]+)$") or ""
end

--=====================================================================
-- WebDAV HTTP 核心（HttpURLConnection，子线程调用）
--   davRequest(method, url, localPath, onProgress) -> ok, code, msg
--   method: GET(下载到文件) / PUT(上传文件) / MKCOL / DELETE / HEAD / PROPFIND
--=====================================================================
-- 信任所有 HTTPS 证书（浏览器能访问的自签名/过期证书站点，Java 默认会握手失败）。
-- 只影响本进程；失败不影响后续（pcall 保护）。
K.sslTrustInited = false
K.gSSLContext = nil
-- 构造（并缓存）信任所有证书的 SSLContext，供 HttpsURLConnection 与原始 SSLSocket 复用
local function getSSLContext()
    if K.gSSLContext then return K.gSSLContext end
    local ctx = nil
    pcall(function()
        local TM = luajava.createProxy("javax.net.ssl.X509TrustManager", {
            checkClientTrusted = function() end,
            checkServerTrusted = function() end,
            getAcceptedIssuers = function() return nil end,
        })
        local Array = luajava.bindClass("java.lang.reflect.Array")
        local TMC = luajava.bindClass("javax.net.ssl.TrustManager")
        local arr = Array.newInstance(TMC, 1)
        Array.set(arr, 0, TM)
        local SC = luajava.bindClass("javax.net.ssl.SSLContext")
        ctx = SC.getInstance("TLS")
        ctx.init(nil, arr, nil)
    end)
    K.gSSLContext = ctx
    return ctx
end
local function allowSelfSignedHttps()
    if K.sslTrustInited then return end
    pcall(function()
        local ctx = getSSLContext()
        if ctx then
            luajava.bindClass("javax.net.ssl.HttpsURLConnection").setDefaultSSLSocketFactory(ctx.getSocketFactory())
        end
        local hv = luajava.createProxy("javax.net.ssl.HostnameVerifier", {
            verify = function() return true end,
        })
        luajava.bindClass("javax.net.ssl.HttpsURLConnection").setDefaultHostnameVerifier(hv)
        K.sslTrustInited = true
    end)
end

local function davRequest(method, url, localPath, onProgress)
    local okAll, code, msg = false, -1, ""
    allowSelfSignedHttps()
    local okCall, err = pcall(function()
        local pr = proxyFromCfg(K.CFG.proxy)
        local conn
        if pr then
            conn = luajava.newInstance("java.net.URL", url).openConnection(pr)
        else
            conn = luajava.newInstance("java.net.URL", url).openConnection()
        end
        -- PROPFIND/MKCOL 禁止走 HttpURLConnection：本环境 OkHttp 的 setRequestMethod 对这两个
        -- 扩展方法会直接抛异常（r27.138 的 PROPFIND、r27.143 的 MKCOL 都踩过）。
        -- 它们一律走 rawHttpRequest 原始 Socket。
        if method == "PROPFIND" or method == "MKCOL" then
            error("内部错误：" .. method .. " 必须走 rawHttpRequest 原始 Socket，勿调用 davRequest")
        end
        conn.setRequestMethod(method)
        conn.setConnectTimeout(15000)
        conn.setReadTimeout(60000)
        conn.setUseCaches(false)
        conn.setInstanceFollowRedirects(true)
        local auth = authHeader()
        if auth ~= "" then conn.setRequestProperty("Authorization", auth) end
        conn.setRequestProperty("User-Agent", "Trime-WebDAV-Sync/1.0")
        if method == "PUT" then
            -- 上传：本地文件 -> 请求体（逐字节，避免 Lua table 当 byte[]）
            conn.setDoOutput(true)
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            local fis = FileInputStream(localPath)
            local out = conn.getOutputStream()
            local fname = baseName(localPath)
            local total, buf = 0, 0
            while true do
                local b = fis.read()
                b = tonumber(b) or tonumber(tostring(b)) or -1
                if b < 0 then break end
                out.write(b)
                total = total + 1
                buf = buf + 1
                if buf >= 16384 then
                    buf = 0
                    if onProgress then onProgress("已传 " .. fname .. " " .. fmtSize(total)) end
                end
            end
            out.flush(); out.close(); fis.close()
            if onProgress then onProgress("上传完成 " .. fname .. " " .. fmtSize(total)) end
        else
            conn.setDoInput(true)
        end

        local rc = conn.getResponseCode()
        code = tonumber(rc) or tonumber(tostring(rc)) or -1
        if code < 200 or code >= 300 then
            msg = "HTTP " .. tostring(code)
            local ins = conn.getErrorStream()
            if ins ~= nil then
                pcall(function()
                    local bos = ByteArrayOutputStream()
                    while true do
                        local b = ins.read()
                        b = tonumber(b) or tonumber(tostring(b)) or -1
                        if b < 0 then break end
                        bos.write(b)
                    end
                    local txt = tostring(String(bos.toByteArray(), StandardCharsets.UTF_8))
                    if txt ~= "" then msg = msg .. " " .. txt:sub(1, 80) end
                    ins.close()
                end)
            end
            pcall(function() conn.disconnect() end)
            return
        end

        if method == "GET" then
            -- 下载：响应体 -> 本地文件
            local parent = localPath:match("^(.*)/[^/]+$")
            if parent then pcall(function() File(parent).mkdirs() end) end
            local ins = conn.getInputStream()
            local fos = FileOutputStream(localPath)
            local fname = baseName(localPath)
            local total, buf = 0, 0
            while true do
                local b = ins.read()
                b = tonumber(b) or tonumber(tostring(b)) or -1
                if b < 0 then break end
                fos.write(b)
                total = total + 1
                buf = buf + 1
                if buf >= 16384 then
                    buf = 0
                    if onProgress then onProgress("已收 " .. fname .. " " .. fmtSize(total)) end
                end
            end
            fos.flush(); fos.close(); ins.close()
            if onProgress then onProgress("下载完成 " .. fname .. " " .. fmtSize(total)) end
            okAll = true
        else
            -- 其它方法读一下响应体（PROPFIND 可返回 XML，交给上层解析）
            local ins = conn.getInputStream()
            if ins ~= nil then
                local bos = ByteArrayOutputStream()
                while true do
                    local b = ins.read()
                    b = tonumber(b) or tonumber(tostring(b)) or -1
                    if b < 0 then break end
                    bos.write(b)
                end
                msg = tostring(String(bos.toByteArray(), StandardCharsets.UTF_8))
                ins.close()
            end
            okAll = true
        end
        pcall(function() conn.disconnect() end)
    end)
    if not okCall and (msg == nil or msg == "") then
        msg = "异常：" .. tostring(err):gsub("[\r\n]", " "):sub(1, 120)
    end
    return okAll, code, msg
end

-- 逐级创建远端目录：WebDAV 的 MKCOL 要求父目录已存在，不能一次建多级。
-- remoteDir 是相对 CFG.url 根的路径（如 "输入法/sync/back"）；从第一级开始逐级 MKCOL。
-- 目录已存在时服务端多返回 405/409，视为成功（跳过）；其余非 2xx 视为失败。
-- 返回 ok, errMsg。CFG.url 本身指向的根视为已存在，不在创建范围内。
local function ensureRemoteDir(remoteDir)
    remoteDir = tostring(remoteDir or ""):gsub("^/+", ""):gsub("/+$", "")
    if remoteDir == "" then return true, "" end
    local cur = ""
    for seg in remoteDir:gmatch("[^/]+") do
        cur = (cur == "") and seg or (cur .. "/" .. seg)
        local dirUrl = encode_url(joinUrl(K.CFG.url, cur))
        -- MKCOL 也走原始 Socket（davRequest 的 setRequestMethod("MKCOL") 在真机 OkHttp 会抛异常）
        local ok, code, msg = rawHttpRequest("MKCOL", dirUrl, "", nil)
        local c = tonumber(code) or -1
        if not ok and c ~= 405 and c ~= 409 then  -- 405/409=目录已存在，视为成功
            return false, "创建目录 " .. cur .. " 失败（HTTP " .. tostring(code) .. "）：" .. tostring(msg)
        end
    end
    return true, ""
end

--=====================================================================
-- 文件夹同步辅助（上传/下载自动识别目录，递归处理）
--=====================================================================
-- 解析 URL → scheme, host, port, path(含 query)。用 java.net.URL 纯解析，不发请求。
local function parseUrlParts(url)
    local scheme, host, port, path = "http", "", 80, "/"
    pcall(function()
        local u = luajava.newInstance("java.net.URL", url)
        scheme = tostring(u.getProtocol()) or "http"
        host = tostring(u.getHost()) or ""
        local p = tonumber(u.getPort()) or -1
        if p and p > 0 then port = p
        elseif scheme == "https" then port = 443 else port = 80 end
        path = tostring(u.getPath()) or "/"
        if path == "" then path = "/" end
        local q = u.getQuery()
        if q ~= nil and tostring(q) ~= "" then path = path .. "?" .. tostring(q) end
    end)
    return scheme, host, port, path
end
-- 用原始 Socket 发一次任意方法的 HTTP 请求（绕开 HttpURLConnection.setRequestMethod
-- 在本环境对 PROPFIND/MKCOL 等扩展方法抛异常的问题）。PROPFIND、MKCOL 共用。
-- 参数：method(方法名) / url / reqBody(请求体字符串) / extraHeaders(额外请求头数组)
-- 返回 ok, code, body（响应正文或诊断）。
rawHttpRequest = function(method, url, reqBody, extraHeaders)
    local okAll, code, body = false, -1, ""
    reqBody = reqBody or ""
    allowSelfSignedHttps()
    local okCall, err = pcall(function()
        local scheme, host, port, path = parseUrlParts(url)
        if host == "" then error("URL 解析失败：" .. tostring(url)) end
        local sock
        local pr = proxyFromCfg(K.CFG.proxy)
        if pr then
            -- 走代理：socket 连代理，HTTP 请求行用绝对 URL
            sock = luajava.newInstance("java.net.Socket")
            local sa = luajava.newInstance("java.net.InetSocketAddress", host, port)
            pcall(function() sock.connect(sa, 15000) end)
            path = url
        elseif scheme == "https" then
            local ctx = getSSLContext()
            if not ctx then error("无法初始化 SSLContext") end
            local sf = ctx.getSocketFactory()
            sock = sf.createSocket(host, port)
        else
            sock = luajava.newInstance("java.net.Socket", host, port)
        end
        pcall(function() sock.setSoTimeout(30000) end)
        local out = sock.getOutputStream()
        local ins = sock.getInputStream()

        local auth = authHeader()
        local lines = {}
        lines[#lines + 1] = method .. " " .. path .. " HTTP/1.1"
        lines[#lines + 1] = "Host: " .. host .. ((port == 80 or port == 443) and "" or (":" .. port))
        lines[#lines + 1] = "User-Agent: Trime-WebDAV-Sync/1.0"
        if extraHeaders then
            for _, h in ipairs(extraHeaders) do lines[#lines + 1] = h end
        end
        lines[#lines + 1] = "Connection: close"
        lines[#lines + 1] = "Content-Length: " .. tostring(#reqBody)
        if auth ~= "" then lines[#lines + 1] = "Authorization: " .. auth end
        local req = table.concat(lines, "\r\n") .. "\r\n\r\n" .. reqBody
        -- 修复：LUA_JAVA_OO=true 下实例方法一律用点号。原来误用冒号 String(req):getBytes(...)
        -- 在 LuaJ 里被解析成 global 'error' 传入，报 "no coercible public method"（main.lua:898）。
        local bytes = String(req).getBytes(StandardCharsets.UTF_8)
        out.write(bytes, 0, bytes.length)
        out.flush()

        -- 逐字节读全部响应（Connection: close，服务端发完即关）
        local bos = ByteArrayOutputStream()
        while true do
            local b = ins.read()
            b = tonumber(b) or tonumber(tostring(b)) or -1
            if b < 0 then break end
            bos.write(b)
        end
        local raw = tostring(String(bos.toByteArray(), StandardCharsets.UTF_8))
        pcall(function() ins.close() end)
        pcall(function() out.close() end)
        pcall(function() sock.close() end)

        -- 解析状态行 + 头 + body
        local hdr, payload = raw:match("^(.-)\r?\n\r?\n(.*)$")
        if not hdr then hdr, payload = raw, "" end
        local first = hdr:match("^([^\r\n]+)")
        code = tonumber(first and first:match("HTTP/%d+%.%d+%s+(%d+)")) or -1
        local lower = hdr:lower()
        if lower:find("transfer%-encoding:[^\r\n]*chunked", 1) then
            -- chunked 解码
            local decoded = {}
            local pos = 1
            while pos <= #payload do
                local nl = payload:find("\r\n", pos, true)
                if not nl then break end
                local sizeLine = payload:sub(pos, nl - 1):match("^%s*(%x+)")
                local sz = sizeLine and tonumber(sizeLine, 16) or 0
                pos = nl + 2
                if sz == 0 then break end
                if pos + sz - 1 > #payload then break end
                decoded[#decoded + 1] = payload:sub(pos, pos + sz - 1)
                pos = pos + sz + 2
            end
            payload = table.concat(decoded)
        end
        body = payload or ""
        if code >= 200 and code < 300 then okAll = true end
    end)
    if not okCall and body == "" then
        body = "异常：" .. tostring(err):gsub("[\r\n]", " "):sub(1, 140)
    end
    return okAll, code, body
end

-- PROPFIND 单次请求（薄包装）：带 body/Depth 头，走原始 Socket。
local function propfindOnce(url, withBody, depth)
    local reqBody = ""
    local hdrs = {}
    if withBody then
        reqBody = '<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:allprop/></D:propfind>'
        hdrs[#hdrs + 1] = "Content-Type: application/xml; charset=UTF-8"
    end
    hdrs[#hdrs + 1] = "Depth: " .. (depth or "1")
    return rawHttpRequest("PROPFIND", url, reqBody, hdrs)
end

-- PROPFIND 列目录（多重兼容）：各服务器对请求体/Depth 要求不同，依次尝试，
-- 任一拿到 2xx（含标准 207）即成功。返回 ok, code, body（XML 或错误正文）。
local function propfind(url)
    -- 依次尝试：标准 body+Depth1 → 无 body+Depth1 → 标准 body+infinity
    local ok, code, body = propfindOnce(url, true, "1")
    if ok then return ok, code, body end
    local ok2, code2, body2 = propfindOnce(url, false, "1")
    if ok2 then return ok2, code2, body2 end
    local ok3, code3, body3 = propfindOnce(url, true, "infinity")
    if ok3 then return ok3, code3, body3 end
    -- 全失败：优先返回含服务端正文的那次诊断，否则返回首个错误码
    if body2 ~= "" and not body2:find("^异常") then return false, code2, body2 end
    if body ~= "" then return false, code, body end
    return false, code3, body3
end
-- 把 PROPFIND 失败转成带原因的提示（针对常见码给针对性说明）
local function propfindErr(rd, code, body)
    local detail = tostring(body or ""):gsub("[\r\n]", " "):sub(1, 120)
    local hint = ""
    if code == 405 or code == 501 then
        hint = "（服务端可能不支持 PROPFIND 列目录，无法同步整个文件夹，请改用单文件同步）"
    elseif code == 401 or code == 403 then
        hint = "（认证或权限不足，请检查 WebDAV 账号/密码或目录权限）"
    elseif code == 404 then
        hint = "（目录不存在或路径错误）"
    end
    return "列目录失败 " .. rd .. "（HTTP " .. tostring(code) .. "）" .. hint ..
           (detail ~= "" and ("：" .. detail) or "")
end
-- URL 解码（PROPFIND 返回的 href 是 %XX 编码）
local function urlDecode(s)
    s = tostring(s or "")
    s = s:gsub("%%(%x%x)", function(h) return string.char(tonumber(h, 16)) end)
    s = s:gsub("+", " ")
    return s
end
--=====================================================================
-- 文件比对（r27.160）
-- 依据：PROPFIND 的 getcontentlength / getlastmodified + 本地 size/mtime，
-- 外加一份「上次同步记录」兜底（服务器常把 mtime 改成上传时刻，不能只看时间）。
-- 原则：只有明确「未变」才跳过；拿不到远端信息时照常传输，绝不少传。
--=====================================================================
K.HTTP_DATE_FMT, K.HTTP_DATE_FMT2 = nil, nil
-- HTTP 日期 → 毫秒时间戳。兼容 RFC1123（WebDAV 标准）与 ISO8601（部分服务端）。
local function httpDateMs(s)
    s = tostring(s or ""):match("^%s*(.-)%s*$")
    if s == "" then return nil end
    local ok, ms = pcall(function()
        if K.HTTP_DATE_FMT == nil then
            local Locale = luajava.bindClass("java.util.Locale")
            K.HTTP_DATE_FMT = luajava.newInstance("java.text.SimpleDateFormat",
                "EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            K.HTTP_DATE_FMT.setTimeZone(luajava.bindClass("java.util.TimeZone").getTimeZone("GMT"))
            K.HTTP_DATE_FMT2 = luajava.newInstance("java.text.SimpleDateFormat",
                "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            K.HTTP_DATE_FMT2.setTimeZone(luajava.bindClass("java.util.TimeZone").getTimeZone("GMT"))
        end
        local d = K.HTTP_DATE_FMT.parse(s)
        if d == nil then d = K.HTTP_DATE_FMT2.parse(s) end
        if d == nil then return nil end
        return tonumber(d.getTime())
    end)
    if ok then return ms end
    return nil
end

-- 从 PROPFIND 的第一个 response 里取单个资源的属性（Depth:0 查单个文件用）
local function parsePropfindStat(xml)
    if not xml or xml == "" then return nil end
    local block = xml:match("<[%w:]-response[^>]*>(.-)</[%w:]-response>")
    if not block then return nil end
    local size = block:match("<[%w:]-getcontentlength[^>]*>%s*(%d+)%s*<")
    local mt   = block:match("<[%w:]-getlastmodified[^>]*>%s*([^<]+)%s*<")
    return {
        isDir = (block:find("<[%w:]-collection%s*/>") ~= nil),
        size  = tonumber(size),
        mtime = httpDateMs(mt),
    }
end

-- 解析 PROPFIND 的 multistatus XML，返回 {{name=相对名, isDir=bool, size=, mtime=},...}
-- 用鸭子类型兼容命名空间前缀（D:collection / collection 都认）。
local function parsePropfind(xml, baseUrl)
    local out = {}
    if not xml or xml == "" then return out end
    local reqPath = ""
    pcall(function()
        local u = luajava.newInstance("java.net.URL", baseUrl)
        reqPath = urlDecode(u.getPath())
    end)
    local reqTrim = reqPath:gsub("/+$", "")
    for block in xml:gmatch("<[%w:]-response[^>]*>(.-)</[%w:]-response>") do
        local href = block:match("<[%w:]-href[^>]*>(.-)</[%w:]-href>")
        if href then
            href = href:match("^%s*(.-)%s*$") or href
            local hrefPath
            local okp, p = pcall(function()
                return luajava.newInstance("java.net.URL", baseUrl, href).getPath()
            end)
            hrefPath = okp and urlDecode(p) or urlDecode(href)
            local name = hrefPath
            local hTrim = hrefPath:gsub("/+$", "")
            if reqTrim ~= "" and hTrim:sub(1, #reqTrim) == reqTrim then
                name = hrefPath:sub(#reqPath + 1)
            end
            name = name:gsub("^/+", ""):gsub("/+$", "")
            if name ~= "" and name ~= "." then
                local isDir = (block:find("<[%w:]-collection%s*/>") ~= nil)
                local size = block:match("<[%w:]-getcontentlength[^>]*>%s*(%d+)%s*<")
                local mt   = block:match("<[%w:]-getlastmodified[^>]*>%s*([^<]+)%s*<")
                out[#out + 1] = {
                    name = name, isDir = isDir,
                    size = tonumber(size), mtime = httpDateMs(mt),
                }
            end
        end
    end
    return out
end
-- 判断远端路径是否为目录：PROPFIND 响应里出现 collection 元素即为目录
local function remoteIsDir(remotePath)
    local url = encode_url(joinUrl(K.CFG.url, remotePath))
    local ok, _, xml = propfind(url)
    if not ok or not xml or xml == "" then return false end
    return xml:find("<[%w:]-collection%s*/>") ~= nil
end
-- 单个远端文件属性：PROPFIND Depth:0。返回 {size=, mtime=, isDir=}；不存在/不支持返回 nil
local function remoteStat(remotePath)
    local url = encode_url(joinUrl(K.CFG.url, remotePath))
    local ok, _, xml = propfindOnce(url, true, "0")
    if not ok then return nil end
    return parsePropfindStat(xml)
end

-- 远端目录索引：相对路径 -> {size, mtime, isDir}。
-- 先试 Depth:infinity 一次拿全；服务端忽略 infinity（只回一层）或直接报错时，
-- 回退逐层 Depth:1。拿不到索引返回 nil，调用方按「全量传输」处理。
local function remoteIndex(rootDir)
    local idx = {}
    local rootUrl = encode_url(joinUrl(K.CFG.url, rootDir))
    local ok, _, xml = propfindOnce(rootUrl, true, "infinity")
    if ok then
        local any, hasNested, hasDir = false, false, false
        for _, it in ipairs(parsePropfind(xml, rootUrl)) do
            idx[it.name] = it; any = true
            if it.name:find("/", 1, true) then hasNested = true end
            if it.isDir then hasDir = true end
        end
        -- 有子目录却没有任何带 "/" 的条目 → 服务端没按 infinity 递归，改用逐层
        if any and (hasNested or not hasDir) then return idx end
    end
    local stack, visited = { { dir = rootDir, prefix = "" } }, 0
    local gotAny = false
    while #stack > 0 and visited < 500 do
        local cur = table.remove(stack)
        local u = encode_url(joinUrl(K.CFG.url, cur.dir))
        local ok2, _, xml2 = propfind(u)
        if not ok2 then return nil end
        for _, it in ipairs(parsePropfind(xml2, u)) do
            local rel = cur.prefix .. it.name
            idx[rel] = it
            gotAny = true
            if it.isDir then
                local child = (cur.dir ~= "" and cur.dir .. "/" or "") .. it.name
                stack[#stack + 1] = { dir = child, prefix = rel .. "/" }
            end
        end
        visited = visited + 1
    end
    return gotAny and idx or nil
end

--=====================================================================
-- 同步记录：remotePath -> {lsize, lmtime, rsize, rmtime}
-- 为什么需要：不少 WebDAV 服务端把文件 mtime 改成「上传时刻」，
-- 光比大小+时间会把刚传过的文件又判成「远端更新」，每次全量重传。
-- 记录本地最后一次同步时的 size/mtime，只要本地没动、远端大小也没变，就跳过。
-- 存 SharedPreferences，一行一条（\t 分隔），最多 4000 条。
--=====================================================================
K.SYNC = {}
K.SYNC_MAX = 4000
-- 记录按「服务器 URL + 远端路径」区分：换 WebDAV 地址/账号时不会拿旧记录误判
local function syncKey(p)
    local base = tostring(K.CFG.url or ""):gsub("/+$", "")
    return base .. "|" .. tostring(p or ""):gsub("^/+", "")
end
local function syncLoad()
    K.SYNC = {}
    local raw = cfgGet("syncRecords", "")
    local n = 0
    for line in tostring(raw):gmatch("[^\r\n]+") do
        local p, ls, lm, rs, rm = line:match("^(.-)\t(%d+)\t(%d+)\t(%d+)\t(%d+)$")
        if p and p ~= "" then
            n = n + 1
            if n > K.SYNC_MAX then break end
            K.SYNC[p] = { lsize = tonumber(ls), lmtime = tonumber(lm),
                        rsize = tonumber(rs), rmtime = tonumber(rm) }
        end
    end
end
local function syncSave()
    local t, n = {}, 0
    for p, r in pairs(K.SYNC) do
        n = n + 1
        if n > K.SYNC_MAX then break end
        t[#t + 1] = string.format("%s\t%d\t%d\t%d\t%d", p,
            r.lsize or 0, r.lmtime or 0, r.rsize or 0, r.rmtime or 0)
    end
    cfgSet("syncRecords", table.concat(t, "\n"))
end
local function syncSet(p, ls, lm, rs, rm)
    if p == nil or p == "" then return end
    K.SYNC[syncKey(p)] = { lsize = tonumber(ls) or 0, lmtime = tonumber(lm) or 0,
                         rsize = tonumber(rs) or 0, rmtime = tonumber(rm) or 0 }
end
syncLoad()

local function localStat(path)
    local ok, size, mt = pcall(function()
        local f = File(path)
        if not f.exists() then return nil end
        return tonumber(f.length()) or 0, tonumber(f.lastModified()) or 0
    end)
    if not ok or size == nil then return nil end
    return size, mt
end

-- 服务器 mtime 常只到秒，本地是毫秒：容忍 2 秒内视为同一时刻
K.CMP_TOL_MS = 2000

-- 上传判定：true = 跳过。
-- 上传方向不能只靠 mtime：服务端常把 mtime 改成上传时刻，本地 > 远端并不能说明
-- 「本地改过」。所以只认同步记录——上次记录的本地 size/mtime 与现在一致（本地没动），
-- 且远端大小仍是上次那份（远端没被别人改），才跳过；其余一律照常上传。
-- 首次同步没有记录 → 全部上传一遍建立记录，从第二次起生效。
local function skipUpload(localPath, remotePath, item)
    if not K.CFG.skipUnchanged then return false end
    local lsize, lmtime = localStat(localPath)
    if not lsize then return false end
    local rsize = item and item.size or nil
    local rec = K.SYNC[syncKey(remotePath)]
    if rec and rec.lsize == lsize and rec.lmtime == lmtime then
        if rsize ~= nil and rec.rsize ~= nil and rsize == rec.rsize then
            return true
        end
    end
    return false
end

-- 下载判定：true = 跳过。记录里远端+本地都没变，或大小相同且远端不比本地新。
local function skipDownload(localPath, remotePath, item)
    if not K.CFG.skipUnchanged then return false end
    local lsize, lmtime = localStat(localPath)
    if not lsize then return false end
    local rsize = item and item.size or nil
    local rmt   = item and item.mtime or nil
    local rec = K.SYNC[syncKey(remotePath)]
    if rec and rec.rsize ~= nil and rec.rsize > 0 then
        -- 记录里没有远端大小时不参与跳过：服务器不返回 getcontentlength 就无法判断远端是否变过
        local remoteSame = (rsize == nil or rsize == rec.rsize)
            and (rmt == nil or rec.rmtime == nil or math.abs(rmt - rec.rmtime) <= 1000)
        if remoteSame and rec.lsize == lsize and rec.lmtime == lmtime then
            return true
        end
    end
    if rsize ~= nil and rsize == lsize and rmt ~= nil and lmtime > 0
        and rmt <= lmtime + K.CMP_TOL_MS then
        return true
    end
    return false
end

-- 递归上传目录：把本地目录下所有文件按相对路径 PUT 到远端目录，并自动 MKCOL 各子目录
local function uploadDir(localDir, remoteDir, onProgress)
    local count, skipped = 0, 0
    remoteDir = tostring(remoteDir or ""):gsub("^/+", ""):gsub("/+$", "")
    -- 先逐级确保远端根目录本身存在（即使本地是空文件夹也要建出远端目录）
    local okRoot, errRoot = ensureRemoteDir(remoteDir)
    if not okRoot then error(errRoot) end
    -- 比对索引：拿不到就按全量上传（首次上传/服务端不支持 PROPFIND 时属于正常情况）
    local idx = nil
    if K.CFG.skipUnchanged then
        idx = remoteIndex(remoteDir)
        if idx == nil and onProgress then onProgress("远端索引不可用，本次全量上传") end
    end
    local function relOf(rp)
        if remoteDir == "" then return rp end
        return rp:sub(#remoteDir + 2)
    end
    local function walk(ld, rd)
        for _, name in ipairs(listDirNames(ld)) do
            local lp = ld .. "/" .. name
            local rp = (rd ~= "" and rd .. "/" or "") .. name
            if File(lp).isDirectory() then
                local okD, errD = ensureRemoteDir(rp)
                if not okD then error(errD) end
                walk(lp, rp)
            else
                local rel = relOf(rp)
                local skip = idx ~= nil and skipUpload(lp, rp, idx[rel])
                if skip then
                    skipped = skipped + 1
                    if onProgress then onProgress("＝ 未变，跳过 " .. rel) end
                else
                    local ok, code, msg = davRequest("PUT", encode_url(joinUrl(K.CFG.url, rp)), lp, onProgress)
                    if not ok then error("上传失败 " .. rp .. "：" .. tostring(msg)) end
                    count = count + 1
                    local ls, lm = localStat(lp)
                    syncSet(rp, ls, lm, ls, 0)
                end
            end
        end
    end
    walk(localDir, remoteDir)
    return count, skipped
end
-- 递归下载目录：PROPFIND 列目录，子目录本地 mkdirs 后递归，文件逐个 GET
local function downloadDir(remoteDir, localDir, onProgress)
    local count, skipped = 0, 0
    remoteDir = tostring(remoteDir or ""):gsub("^/+", ""):gsub("/+$", "")
    local function walk(rd, ld, prefix)
        pcall(function() File(ld).mkdirs() end)
        local dirUrl = encode_url(joinUrl(K.CFG.url, rd))
        local ok, code, xml = propfind(dirUrl)
        if not ok then error(propfindErr(rd, code, xml)) end
        for _, it in ipairs(parsePropfind(xml, dirUrl)) do
            local rp = (rd ~= "" and rd .. "/" or "") .. it.name
            local rel = prefix .. it.name
            local lp = ld .. "/" .. it.name
            if it.isDir then
                walk(rp, lp, rel .. "/")
            else
                if skipDownload(lp, rp, it) then
                    skipped = skipped + 1
                    if onProgress then onProgress("＝ 未变，跳过 " .. rel) end
                else
                    local ok2, _, msg2 = davRequest("GET", encode_url(joinUrl(K.CFG.url, rp)), lp, onProgress)
                    if not ok2 then error("下载失败 " .. rp .. "：" .. tostring(msg2)) end
                    count = count + 1
                    local ls, lm = localStat(lp)
                    -- 服务器不返回 getcontentlength 时不写记录，避免下次误判「未变」
                    if it.size ~= nil then syncSet(rp, ls, lm, it.size, it.mtime) end
                end
            end
        end
    end
    walk(remoteDir, localDir, "")
    return count, skipped
end

-- 连通性探测：用 GET（与实际下载同方法），只读状态码、不下载响应体。
-- 比 PROPFIND 更贴近真实同步能力，且不受部分服务器禁用 PROPFIND 的影响。
-- 只要能拿到 HTTP 状态码（含 401/403/404/405）都视为"服务器可达"——因为浏览器能访问，
-- 说明网络/证书层通；401/403 只是凭据问题，会在 msg 里提示。
-- 真正失败 = 连状态码都拿不到（握手失败/超时/DNS 等），此时把异常详情写进 msg。
local function probeGet(url)
    local okAll, code, msg = false, -1, ""
    allowSelfSignedHttps()
    local okCall, err = pcall(function()
        local pr = proxyFromCfg(K.CFG.proxy)
        local conn
        if pr then
            conn = luajava.newInstance("java.net.URL", url).openConnection(pr)
        else
            conn = luajava.newInstance("java.net.URL", url).openConnection()
        end
        conn.setRequestMethod("GET")
        conn.setConnectTimeout(15000)
        conn.setReadTimeout(15000)
        conn.setUseCaches(false)
        conn.setInstanceFollowRedirects(true)
        local auth = authHeader()
        if auth ~= "" then conn.setRequestProperty("Authorization", auth) end
        conn.setRequestProperty("User-Agent", "Trime-WebDAV-Sync/1.0")
        local rc = conn.getResponseCode()
        code = tonumber(rc) or tonumber(tostring(rc)) or -1
        if code > 0 then
            -- 拿到任何 HTTP 状态码都说明服务器可达（网络+TLS 通）；
            -- 401/403 仅提示凭据可能不对，但服务器本身是通的。
            okAll = true
            if code == 401 or code == 403 then
                msg = "服务器可达，但认证被拒（HTTP " .. code .. "，请检查用户名/密码或 Authorization 头）"
            else
                msg = "服务器可达（HTTP " .. code .. "）"
            end
        end
        pcall(function() conn.disconnect() end)
    end)
    if not okCall and not okAll then
        msg = "连接异常：" .. tostring(err):gsub("[\r\n]", " "):sub(1, 140)
    end
    return okAll, code, msg
end

--=====================================================================
-- 本地文件复制（本地 → 本地）
--=====================================================================
local function copyFile(src, dst)
    local okAll, err = false, ""
    pcall(function()
        local fis = FileInputStream(src)
        local parent = dst:match("^(.*)/[^/]+$")
        if parent then File(parent).mkdirs() end
        local fos = FileOutputStream(dst)
        while true do
            local b = fis.read()
            b = tonumber(b) or tonumber(tostring(b)) or -1
            if b < 0 then break end
            fos.write(b)
        end
        fos.flush(); fos.close(); fis.close()
        okAll = true
    end)
    if not okAll then err = "复制失败：" .. tostring(src) .. " → " .. tostring(dst) end
    return okAll, err
end

--=====================================================================
-- librime 交互（静态方法 + 实例方法）
--=====================================================================
getRimeClass = function()
    local cls = nil
    pcall(function() cls = luajava.bindClass("com.osfans.trime.core.Rime") end)
    return cls
end
local function rimeSetProperty(k, v)
    local ok, err = false, ""
    pcall(function()
        local RimeCls = getRimeClass()
        RimeCls.setRimeProperty(k, v)
        ok = true
    end)
    return ok, err
end
local function rimeSetOption(k, on)
    local ok = false
    pcall(function()
        local RimeCls = getRimeClass()
        RimeCls.setRimeOption(k, on and true or false)
        ok = true
    end)
    return ok
end
-- 读取 property / option 当前值（静态 native，09-runtime-property.patch 提供 getRimeProperty）
local function rimeGetProperty(k)
    local v = ""
    pcall(function()
        local RimeCls = getRimeClass()
        v = tostring(RimeCls.getRimeProperty(k) or "")
    end)
    return v
end
local function rimeGetOption(k)
    local v = false
    pcall(function()
        local RimeCls = getRimeClass()
        v = (RimeCls.getRimeOption(k) == true)
    end)
    return v
end
-- 取当前毫秒（Java System.currentTimeMillis，比 os.time 精度高）
local function nowMs()
    local t = 0
    pcall(function() t = tonumber(luajava.bindClass("java.lang.System").currentTimeMillis()) or 0 end)
    return t
end
local function napMs(ms)
    pcall(function() luajava.bindClass("java.lang.Thread").sleep(math.floor(ms)) end)
end
local function rimeSync()
    local ok, ret = false, false
    pcall(function()
        local RimeCls = getRimeClass()
        ret = RimeCls.syncRimeUserData()
        ok = true
    end)
    return ok, ret
end
-- 引擎维护状态。返回 hasApi, busy：
--   hasApi=false → 当前 APK 没有 queryMaintenanceState()（未打 28-SyncStateQuery 补丁，
--                  或 Java 更新了但 .so 没重编 → UnsatisfiedLinkError），调用方只能定时等待；
--   busy=true    → 维护中，此时 native 的 session() 恒返回 0，任何键处理/读 property 都是空。
-- Rime 侧：MAINTENANCE_BUSY=1 / MAINTENANCE_IDLE=0 / MAINTENANCE_UNKNOWN=-1。
-- 只有拿到 0 才算真完成；-1 必须当「未知」，不能当「空闲」。
local function rimeMaintenance()
    local hasApi, busy = false, false
    pcall(function()
        local RimeCls = getRimeClass()
        if RimeCls ~= nil then
            local v = tonumber(RimeCls.queryMaintenanceState())
            if v ~= nil then
                hasApi = (v ~= -1)
                busy = (v == 1)
            end
        end
    end)
    return hasApi, busy
end
local function rimeDeploy()
    local ok = false
    pcall(function()
        -- 工具是独立进程，没有服务实例注入；直接用静态 native：exitRime + startRime(true)
        local RimeCls = getRimeClass()
        RimeCls.exitRime()
        RimeCls.startRime(true)
        ok = true
    end)
    return ok
end

--=====================================================================
-- 流程数据模型
-- 每个节点：{ type=块类型, ... 参数 }
--   下载:   { type="下载", items={"本地名|远端相对路径", ...} }
--   上传:   { type="上传", items={"本地路径|远端相对路径", ...} }
--   librime交互: { type="librime交互", kind="property|option", key=, value=, on=bool }
--   同步:   { type="同步" }
--   复制文件: { type="复制文件", items={"源|目标", ...} }
--   部署:   { type="部署" }
--=====================================================================
local function defaultFlow()
    return {
        { type = "下载", items = {} },
        { type = "同步" },
        { type = "上传", items = {} },
    }
end
-- 识别旧的出厂默认流程（下载 / librime交互(trime_action) / sync / 上传 四步），
-- 用于自动迁移到新的三步默认流程；只匹配"恰好是旧出厂默认"，用户改过的流程不受影响。
local function isLegacyDefaultFlow(flow)
    if type(flow) ~= "table" or #flow ~= 4 then return false end
    local a, b, c, d = flow[1], flow[2], flow[3], flow[4]
    if not (a and b and c and d) then return false end
    if a.type ~= "下载" then return false end
    if b.type ~= "librime交互" or b.key ~= "trime_action" then return false end
    if c.type ~= "sync" and c.type ~= "同步" then return false end
    if d.type ~= "上传" then return false end
    return true
end
K.FLOW_KEY = "flow"
local function loadFlow()
    local raw = cfgGet(K.FLOW_KEY, "")
    if raw == "" then return defaultFlow() end
    local ok, fn = pcall(loadstring or load, "return " .. raw)
    if ok and type(fn) == "function" then
        local ok2, v = pcall(fn)
        if ok2 and type(v) == "table" and #v > 0 then
            if isLegacyDefaultFlow(v) then return defaultFlow() end  -- 旧出厂默认 → 迁移
            return v
        end
    end
    return defaultFlow()
end
local function dumpValue(v)
    if type(v) == "table" then
        local parts = {}
        -- 【关键修复 r27.150】字符串 key 在 Lua 表构造函数里必须写成 ["key"]=value，
        --   原来写成 string.format("%q=%s") 生成 "key"=value（缺方括号）→ loadstring 语法错误
        --   → loadFlow/loadProfiles 的 pcall(fn) 恒失败 → 永远回退默认流程。
        --   这就是"选择其它流程后下次打开仍是默认流程"的真正根因。
        local n = #v
        local isArray = (n > 0)
        -- 先输出数组部分（按下标顺序，稳定）
        if isArray then
            for i = 1, n do parts[#parts + 1] = dumpValue(v[i]) end
        end
        -- 再输出非数组 key（字符串 key 或超出数组范围的 key），跳过已被数组覆盖的 1..n
        for k, x in pairs(v) do
            local isArrayKey = (type(k) == "number" and k >= 1 and k <= n and k == math.floor(k))
            if not isArrayKey then
                if type(k) == "number" then
                    parts[#parts + 1] = string.format("[%s]=%s", tostring(k), dumpValue(x))
                else
                    parts[#parts + 1] = string.format("[%q]=%s", tostring(k), dumpValue(x))
                end
            end
        end
        return "{" .. table.concat(parts, ",") .. "}"
    elseif type(v) == "boolean" then
        return v and "true" or "false"
    elseif type(v) == "number" then
        return tostring(v)
    else
        return string.format("%q", tostring(v))
    end
end
local function saveFlow(flow)
    cfgSet(K.FLOW_KEY, dumpValue(flow))
end
K.FLOW = loadFlow()

-- 流程列表：保存过的命名流程（含内置默认流程）
K.PROFILE_KEY = "flow_profiles"
local function loadProfiles()
    local out = {}
    local raw = cfgGet(K.PROFILE_KEY, "")
    if raw ~= "" then
        local ok, fn = pcall(loadstring or load, "return " .. raw)
        if ok and type(fn) == "function" then
            local ok2, v = pcall(fn)
            if ok2 and type(v) == "table" then out = v end
        end
    end
    -- 缺则补内置；旧出厂 4 步默认流程自动迁移为新 3 步；用户自定义默认流程原样保留
    if out["默认流程"] == nil or isLegacyDefaultFlow(out["默认流程"]) then
        out["默认流程"] = defaultFlow()
    end
    return out
end
local function saveProfiles(p)
    local copy = {}
    for k, v in pairs(p) do copy[k] = v end   -- 默认流程也一并持久化（用户可改动它）
    cfgSet(K.PROFILE_KEY, dumpValue(copy))
end
K.PROFILES = loadProfiles()
K.CUR_FLOW_NAME = cfgGet("flow_current_name", "默认流程")

-- 稳定序列化：键排序，用于流程内容签名去重（不受 pairs 遍历顺序影响）
local function stableDump(v)
    if type(v) == "table" then
        local keys = {}
        for k in pairs(v) do keys[#keys + 1] = k end
        table.sort(keys, function(a, b) return tostring(a) < tostring(b) end)
        local parts = {}
        for _, k in ipairs(keys) do
            parts[#parts + 1] = stableDump(k) .. "=" .. stableDump(v[k])
        end
        return "{" .. table.concat(parts, ",") .. "}"
    elseif type(v) == "boolean" then
        return v and "true" or "false"
    elseif type(v) == "number" then
        return tostring(v)
    end
    return string.format("%q", tostring(v))
end

-- 执行成功后：把当前工作区 FLOW 回写到「当前流程」（CUR_FLOW_NAME），不新增流程。
-- 只有流程列表里的【保存当前为新流程】才会新增命名流程。内容无变化则跳过（返回 false）。
local function autoSaveFlowOnSuccess()
    local name = (K.CUR_FLOW_NAME ~= "" and K.CUR_FLOW_NAME) or "默认流程"
    if K.PROFILES[name] and stableDump(K.PROFILES[name]) == stableDump(K.FLOW) then
        return false, name   -- 已是最新，无需写入
    end
    local clone = {}
    for k, nd in ipairs(K.FLOW) do clone[k] = nd end
    K.PROFILES[name] = clone
    saveProfiles(K.PROFILES)
    return true, name
end

-- 安全读取偏好（与输入法 Function.getPref 同源，不碰 native）
local function readPref(key, def)
    local out = def
    pcall(function()
        local F = luajava.bindClass("com.osfans.trime.util.Function")
        local v = F.getPref(activity).getString(key, def)
        if v ~= nil then out = tostring(v) end
    end)
    if out == def then
        pcall(function()
            local PM = luajava.bindClass("android.preference.PreferenceManager")
            local v = PM.getDefaultSharedPreferences(activity).getString(key, def)
            if v ~= nil then out = tostring(v) end
        end)
    end
    return out
end
local function writePref(key, val)
    local okAll = false
    pcall(function()
        local F = luajava.bindClass("com.osfans.trime.util.Function")
        F.getPref(activity).edit().putString(key, tostring(val)).commit()
        okAll = true
    end)
    if not okAll then
        pcall(function()
            local PM = luajava.bindClass("android.preference.PreferenceManager")
            PM.getDefaultSharedPreferences(activity).edit().putString(key, tostring(val)).commit()
            okAll = true
        end)
    end
    return okAll
end

--=====================================================================
-- 进度显示状态（执行时右栏由流程树切换为逐步进度列表）
--   STATE.pane = "flow" | "progress"
--   progressRows[i] = 第 i 步的 TextView（主线程创建，子线程更新）
--=====================================================================
K.STATE = { busy = false, selected = 1, pane = "flow" }
K.progressRows = {}

local function showFlowPane()
    ui(function()
        if K.ids.paneFlow then K.ids.paneFlow.setVisibility(0) end       -- VISIBLE
        if K.ids.paneProgress then K.ids.paneProgress.setVisibility(8) end -- GONE
        if K.ids.btnBackFlow then K.ids.btnBackFlow.setVisibility(8) end
        if K.ids.tvPaneTitle then K.ids.tvPaneTitle.setText("流程树（从上到下依次执行）") end
        K.STATE.pane = "flow"
    end)
end
local function showProgressPane()
    ui(function()
        if K.ids.paneFlow then K.ids.paneFlow.setVisibility(8) end
        if K.ids.paneProgress then K.ids.paneProgress.setVisibility(0) end
        if K.ids.btnBackFlow then K.ids.btnBackFlow.setVisibility(8) end
        if K.ids.tvPaneTitle then K.ids.tvPaneTitle.setText("执行进度") end
        K.STATE.pane = "progress"
    end)
end
local function resetProgressRows(total)
    K.progressRows = {}
    ui(function()
        if K.ids.progressList then K.ids.progressList.removeAllViews() end
        for i = 1, total do
            local tv = TextView(activity)
            tv.setText(string.format("%d/%d  等待…", i, total))
            tv.setTextSize(13); tv.setTextColor(C.muted)
            tv.setPadding(dp(4), dp(6), dp(4), dp(6))
            pcall(function()
                tv.setBackground(roundBg(K.深色 and 0xFF21262D or 0xFFFFFFFF, dp(6)))
            end)
            K.ids.progressList.addView(tv, LinearLayout.LayoutParams(-1, -2))
            local gap = TextView(activity); gap.setText("")
            K.ids.progressList.addView(gap, LinearLayout.LayoutParams(-1, dp(6)))
            K.progressRows[i] = tv
        end
    end)
end
local function setProgressRow(i, text, color)
    ui(function()
        local tv = K.progressRows[i]
        if tv then
            tv.setText(tostring(text))
            if color then tv.setTextColor(color) end
        end
    end)
end
local function finishProgressPane(msg, color)
    ui(function()
        if K.ids.tvPaneTitle then K.ids.tvPaneTitle.setText("执行完成") end
        if K.ids.btnBackFlow then K.ids.btnBackFlow.setVisibility(0) end   -- VISIBLE
        if K.ids.tvDone then
            K.ids.tvDone.setText(tostring(msg))
            K.ids.tvDone.setTextColor(color or C.green)
        end
        K.STATE.pane = "progress"
    end)
end
local function appendLog(text)
    flow(text)
end

--=====================================================================
-- 主题/方案/函数块执行辅助（依赖 FLOW/readPref/writePref/appendLog，放此处定义）
--=====================================================================
-- 主题应用：默认重应用当前主题；可指定主题名。
-- 真机切主题两步：① ThemeManager.setTheme 重载数据/写偏好；② mRootInputView.setTheme 重建键盘视图。
-- 主路径走官方入口 TrimeService.getInstance().setTheme(name)，①②一次完成，即时生效。
-- 【r27.155 关键修复】本工具流程在【子线程】执行；setTheme 内部要操作 Android View（removeAllViews+
-- initView），View 操作必须在【主线程】，子线程调用抛 CalledFromWrongThreadException → 被 pcall
-- 吞掉 → 总是走降级，表现就是"键盘下次显示才生效"。主题工作室成功正因其 uiHandler 在主线程调用。
-- 因此把主路径投递到主线程同步执行（CountDownLatch 等结果），拿回真实异常；降级路径仍留子线程。
local function rimeApplyTheme(name)
    local target = tostring(name or "")
    if target == "" then
        pcall(function() target = tostring(Config.getTheme() or "") end)
    end
    local ok, err, how = false, "", ""
    pcall(function() flow("THEME BEGIN target=" .. tostring(target)) end)

    -- 在主线程执行 setTheme，同步等待结果。用 Lua 闭包捕获结果，主线程回调里写、子线程 latch 等。
    local mainOk, mainErr = false, ""
    local Latch = nil
    pcall(function() Latch = luajava.bindClass("java.util.concurrent.CountDownLatch") end)
    local ranOnMain = false
    -- 若当前已是主线程，直接同步调用，避免"投递主线程 + 等待主线程"自锁
    local onUiThread = false
    pcall(function()
        local T = luajava.bindClass("java.lang.Thread")
        onUiThread = (tostring(T.currentThread().getName()) == "main")
    end)
    if onUiThread then
        local callOk, callErr = pcall(function()
            local Svc = luajava.bindClass("com.osfans.trime.TrimeService")
            local inst = Svc and Svc.getInstance()
            if not inst then error("输入法服务未运行（getInstance 为 nil）") end
            inst.setTheme(target)
        end)
        if callOk then mainOk = true; ranOnMain = true
        else mainErr = tostring(callErr) end
    elseif Latch then
        local done = luajava.newInstance("java.util.concurrent.CountDownLatch", 1)
        local job = luajava.createProxy("java.lang.Runnable", {
            run = function()
                local callOk, callErr = pcall(function()
                    local Svc = luajava.bindClass("com.osfans.trime.TrimeService")
                    if not Svc then error("无法绑定 TrimeService 类") end
                    local inst = Svc.getInstance()
                    if not inst then error("输入法服务未运行（getInstance 为 nil）") end
                    inst.setTheme(target)
                end)
                if callOk then
                    mainOk = true
                else
                    mainErr = tostring(callErr)
                    pcall(function() flow("THEME 主线程 setTheme 异常=" .. tostring(callErr)) end)
                end
                pcall(function() done.countDown() end)
            end,
        })
        pcall(function()
            activity.runOnUiThread(job)
            ranOnMain = true
        end)
        if ranOnMain then
            -- 最多等 3 秒，避免主线程卡住时流程永久阻塞
            pcall(function() done.await(3, luajava.bindClass("java.util.concurrent.TimeUnit").SECONDS) end)
        end
    end

    if ranOnMain and mainOk then
        ok, how = true, "TrimeService.setTheme（完整重建·主线程）"
    else
        -- 主路径未成功：记录原因，降级到①（纯写偏好，子线程可做）
        if ranOnMain then
            err = mainErr ~= "" and mainErr or "主线程 setTheme 未返回成功"
        else
            err = "无法投递到主线程（CountDownLatch/runOnUiThread 不可用）"
        end
        local ok2, e2 = pcall(function()
            local TM = luajava.bindClass("com.osfans.trime.theme.ThemeManager")
            if not TM then error("ThemeManager 不可用") end
            TM.setTheme(target)
        end)
        if ok2 then
            ok, how = true, "ThemeManager.setTheme（降级：键盘下次显示时生效）"
        else
            err = err .. "；降级失败：" .. tostring(e2)
        end
    end
    pcall(function()
        flow("THEME ok=" .. tostring(ok) .. " how=" .. tostring(how) .. " err=" .. tostring(err))
    end)
    local msg
    if ok then
        msg = "主题[" .. target .. "]已应用：" .. how
    else
        msg = "主题应用失败：" .. err
    end
    return ok, msg
end

-- 方案应用：调 native Rime.selectRimeSchema(id) 对当前 session 立即切换方案。
-- select_schema_id 只是输入法切方案后写入的镜像记录，不是切换入口，单独写它无效。
-- 留空=重应用当前方案（读 native 当前 id，回退偏好）。成功后同步写镜像偏好保持一致。
-- 失败降级：只写偏好，提示重启输入法。
local function rimeApplySchema(schemaId)
    local ok, msg = false, ""
    local target = tostring(schemaId or "")
    if target == "" then
        pcall(function()
            local RimeCls = getRimeClass()
            if RimeCls then target = tostring(RimeCls.getCurrentRimeSchema() or "") end
        end)
        if target == "" or target == ".default" then target = readPref("select_schema_id", "") end
    end
    if target == "" or target == ".default" then
        return false, "无法确定方案 id（请填写）"
    end
    pcall(function()
        local RimeCls = getRimeClass()
        if RimeCls then ok = (RimeCls.selectRimeSchema(target) and true) or false end
    end)
    pcall(function() writePref("select_schema_id", target) end)  -- 同步镜像偏好
    if ok then
        msg = "方案[" .. target .. "]已应用"
    else
        msg = "方案[" .. target .. "]即时切换失败，已写偏好，重启输入法生效"
    end
    return ok, msg
end

-- 函数块：执行用户写入的 Lua 代码。注入辅助表 WD 与常用全局。
--   · 用户代码默认模板已用 pcall 包裹（出错由模板内的 pcall 处理），此处不再重复包裹；
--     仅保留编译阶段的 pcall 以防语法错误导致崩溃。
--   · delayMs：执行完成后的延时（毫秒），在子线程 sleep，不阻塞 UI；
--     代码内也可用 WD.sleep(ms) 主动延时。
local function runUserCode(code, delayMs)
    local fn, cerr = pcall(loadstring or load, tostring(code or ""))
    if not fn or type(fn) ~= "function" then
        return false, "代码语法错误：" .. tostring(cerr or fn)
    end
    local f = fn
    local function nap(ms)
        local d = tonumber(ms) or 0
        if d > 0 then
            pcall(function() luajava.bindClass("java.lang.Thread").sleep(math.floor(d)) end)
        end
    end
    -- 辅助表：函数块里可用 WD.log / WD.toast / WD.cfg / WD.flow / WD.sleep 等
    _G.WD = {
        log = function(s) flow(tostring(s)) end,
        toast = function(s) K.showToast(tostring(s)) end,
        setProgress = function(s) appendLog(tostring(s)) end,
        sleep = nap,
        cfg = K.CFG,
        flow = K.FLOW,
        dataDir = dataDir,
        userDataDir = userDataDir,
        readPref = readPref,
        writePref = writePref,
        rime = getRimeClass(),
        activity = activity,
    }
    f()  -- 用户代码默认已 pcall 包裹，这里直接执行，不再额外包一层
    nap(delayMs)
    return true, ""
end

--=====================================================================
-- 流程执行器（子线程串行执行，主线程刷 UI）
--=====================================================================
local function runFlow(onlyIndex)
    if K.STATE.busy then K.tip("正在执行，请稍候…") return end
    local isSingle = type(onlyIndex) == "number" and K.FLOW[onlyIndex] ~= nil
    -- 构建执行列表：单步运行只取指定节点，否则按流程树顺序取全部
    local steps = {}
    if isSingle then
        steps[1] = { index = onlyIndex, node = K.FLOW[onlyIndex] }
    else
        for i, n in ipairs(K.FLOW) do steps[#steps + 1] = { index = i, node = n } end
    end
    if #steps == 0 then K.tip("流程为空，请先加入功能块") return end
    -- 先做 WebDAV 基本校验（只有存在下载/上传块时才需要 URL）
    local needNet = false
    for _, ent in ipairs(steps) do
        if ent.node.type == "下载" or ent.node.type == "上传" then needNet = true end
    end
    if needNet and (K.CFG.url == nil or K.CFG.url == "") then
        K.tip("请先在【设置】里填 WebDAV URL")
        return
    end
    K.STATE.busy = true
    local total = #steps
    showProgressPane()
    resetProgressRows(total)
    ui(function()
        if K.ids and K.ids.btnRun then K.ids.btnRun.setText("执行中…") end
        if K.ids.tvDone then K.ids.tvDone.setText("") end
    end)
    appendLog(isSingle and ("单步执行第 " .. onlyIndex .. " 步…") or "准备执行…")

    local runner = luajava.createProxy("java.lang.Runnable", {
        run = function()
            local failed = 0
            -- r27.166：执行前先给每个「等待」型 librime 交互块拍一份基线值。
            -- 原来基线是在等待开始时才读的，如果触发在上一块、或 librime 回传极快，
            -- 读到的基线就已经是结果值，之后怎么轮询都「没有变化」→ 收到结果仍超时。
            -- r27.171：这份快照只是兜底；某个键若被流程里前面的块写入过，那条分支
            -- 在写入成功时会把它改写成「刚写入的值」，那才是更可靠的基线。
            local base = {}
            for _, ent0 in ipairs(steps) do
                local nn0 = ent0.node
                if nn0 and nn0.type == "librime交互" and (nn0.mode or "set") == "wait" then
                    local wk0 = tostring(nn0.watchKey or "")
                    if wk0 == "" then wk0 = tostring(nn0.key or "") end
                    local kd0 = tostring(nn0.kind or "property")
                    if wk0 ~= "" then
                        local bk0 = kd0 .. "\1" .. wk0
                        if base[bk0] == nil then
                            local v0 = ""
                            pcall(function()
                                local rc0 = getRimeClass()
                                if kd0 == "option" then
                                    v0 = (rc0.getRimeOption(wk0) == true) and "true" or "false"
                                else
                                    v0 = tostring(rc0.getRimeProperty(wk0) or "")
                                end
                            end)
                            base[bk0] = v0
                        end
                    end
                end
            end
            K.RUN_BASE = base
            for si, ent in ipairs(steps) do
                if K.STATE.busy == false then break end
                local i = si          -- 进度行序号（与 progressRows 行数一致）
                local node = ent.node
                local typ = node.type
                appendLog(string.format("[%d/%d] %s 开始", i, total, typ))
                setProgressRow(i, string.format("%d/%d  %s 进行中…", i, total, typ), C.accent)
                local stepOk, stepMsg = true, ""

                if typ == "下载" then
                    local items = node.items or {}
                    if #items == 0 then
                        stepOk, stepMsg = false, "未配置下载项"
                    else
                        local dlN, skipN = 0, 0
                        for _, it in ipairs(items) do
                            local localName, remotePath = it:match("^([^|]+)|(.+)$")
                            if not localName then stepOk, stepMsg = false, "下载项格式错误：" .. tostring(it) break end
                            local localPath = expandPath(localName)
                            local prog = function(p)
                                appendLog("  " .. p)
                                -- 文件名+字节数另起一行：第一行=步骤进度/类型，第二行=传输详情
                                setProgressRow(i, string.format("%d/%d  %s\n%s", i, total, typ, p), C.accent)
                            end
                            -- 自动识别目录：远端路径以 / 结尾，或 PROPFIND 判定为目录 → 递归下载整个文件夹
                            local asDir = remotePath:sub(-1) == "/"
                            if not asDir then pcall(function() asDir = remoteIsDir(remotePath) end) end
                            if asDir then
                                appendLog("下载文件夹 " .. remotePath .. " → " .. localPath .. "/")
                                local dok, dn, ds = pcall(function() return downloadDir(remotePath, localPath, prog) end)
                                if not dok or not dn then
                                    stepOk = false
                                    stepMsg = "下载文件夹失败：" .. tostring(dn)
                                    break
                                end
                                dlN = dlN + (tonumber(dn) or 0)
                                skipN = skipN + (tonumber(ds) or 0)
                                appendLog("  已下载 " .. tostring(dn) .. " 个文件"
                                    .. ((tonumber(ds) or 0) > 0 and ("，跳过 " .. tostring(ds) .. " 个未变") or ""))
                            else
                                local url = encode_url(joinUrl(K.CFG.url, remotePath))
                                appendLog("下载 " .. remotePath .. " → " .. localPath)
                                -- r27.160：先查远端属性比对；未变就不发 GET（省流量、不重写本地文件）
                                local item = nil
                                if K.CFG.skipUnchanged then item = remoteStat(remotePath) end
                                if item ~= nil and skipDownload(localPath, remotePath, item) then
                                    skipN = skipN + 1
                                    appendLog("  ＝ 未变，跳过 " .. remotePath)
                                else
                                    local ok, code, msg = davRequest("GET", url, localPath, prog)
                                    if not ok then stepOk, stepMsg = false, remotePath .. " 下载失败 " .. tostring(msg) break end
                                    dlN = dlN + 1
                                    local ls, lm = localStat(localPath)
                                    if item ~= nil and item.size ~= nil then
                                        syncSet(remotePath, ls, lm, item.size, item.mtime)
                                    end
                                end
                            end
                        end
                        if stepOk then
                            stepMsg = "下载完成：" .. dlN .. " 个"
                                .. (skipN > 0 and ("，跳过 " .. skipN .. " 个未变") or "")
                        end
                    end

                elseif typ == "上传" then
                    local items = node.items or {}
                    if #items == 0 then
                        stepOk, stepMsg = false, "未配置上传项"
                    else
                        local upN, skipN = 0, 0
                        for _, it in ipairs(items) do
                            local localPath, remotePath = it:match("^([^|]+)|(.+)$")
                            if not localPath then stepOk, stepMsg = false, "上传项格式错误：" .. tostring(it) break end
                            localPath = expandPath(localPath)
                            local f = File(localPath)
                            if not f.exists() then
                                stepOk, stepMsg = false, "本地路径不存在：" .. localPath break
                            end
                            local prog = function(p)
                                appendLog("  " .. p)
                                -- 文件名+字节数另起一行：第一行=步骤进度/类型，第二行=传输详情
                                setProgressRow(i, string.format("%d/%d  %s\n%s", i, total, typ, p), C.accent)
                            end
                            -- 自动识别目录：本地路径是文件夹 → 递归上传整个文件夹
                            local isDir = false
                            pcall(function() isDir = f.isDirectory() end)
                            if isDir then
                                -- 远端目录本身逐级创建（父目录不存在也能建）；uploadDir 内部也会逐级补齐
                                local okD, errD = ensureRemoteDir(remotePath)
                                if not okD then stepOk, stepMsg = false, errD break end
                                appendLog("上传文件夹 " .. localPath .. " → " .. remotePath .. "/")
                                local dok, dn, ds = pcall(function() return uploadDir(localPath, remotePath, prog) end)
                                if not dok or not dn then
                                    stepOk = false
                                    stepMsg = "上传文件夹失败：" .. tostring(dn)
                                    break
                                end
                                upN = upN + (tonumber(dn) or 0)
                                skipN = skipN + (tonumber(ds) or 0)
                                appendLog("  已上传 " .. tostring(dn) .. " 个文件"
                                    .. ((tonumber(ds) or 0) > 0 and ("，跳过 " .. tostring(ds) .. " 个未变") or ""))
                            else
                                -- 单文件：逐级创建父目录（多级不存在的路径也能一路自建）
                                local remoteDir = remotePath:match("^(.*)/[^/]+$")
                                if remoteDir and remoteDir ~= "" then
                                    local okD, errD = ensureRemoteDir(remoteDir)
                                    if not okD then stepOk, stepMsg = false, errD break end
                                end
                                local url = encode_url(joinUrl(K.CFG.url, remotePath))
                                appendLog("上传 " .. localPath .. " → " .. remotePath)
                                -- r27.160：先查远端属性比对；未变就不 PUT
                                local item = nil
                                if K.CFG.skipUnchanged then item = remoteStat(remotePath) end
                                if item ~= nil and skipUpload(localPath, remotePath, item) then
                                    skipN = skipN + 1
                                    appendLog("  ＝ 未变，跳过 " .. remotePath)
                                else
                                    local ok, code, msg = davRequest("PUT", url, localPath, prog)
                                    if not ok then stepOk, stepMsg = false, remotePath .. " 上传失败 " .. tostring(msg) break end
                                    upN = upN + 1
                                    local ls, lm = localStat(localPath)
                                    syncSet(remotePath, ls, lm, ls, 0)
                                end
                            end
                        end
                        if stepOk then
                            stepMsg = "上传完成：" .. upN .. " 个"
                                .. (skipN > 0 and ("，跳过 " .. skipN .. " 个未变") or "")
                        end
                    end

                elseif typ == "librime交互" then
                    local kind = node.kind or "property"
                    local k = node.key or ""
                    local mode = node.mode or "set"
                    if k == "" then
                        stepOk, stepMsg = false, "未设置键名"
                    else
                        -- 1) 先执行写入（property / option）
                        local setOk = false
                        if kind == "property" then
                            setOk = rimeSetProperty(k, tostring(node.value or ""))
                        elseif kind == "option" then
                            setOk = rimeSetOption(k, node.on == true)
                        else
                            stepOk, stepMsg = false, "未知交互类型：" .. tostring(kind)
                        end

                        if stepOk and setOk then
                            -- r27.171：本块成功写入了 k，就把基线改写成「刚写入的那个值」。
                            -- r27.166 这里是把快照直接删掉，逼后面的等待块现读一个基线；
                            -- 而 librime 回传若比第一次轮询还快，现读到的基线就是结果值，
                            -- 之后 finalVal == initVal 恒成立 → 明明收到数据也判超时（实测现象）。
                            -- 用写入值当基线就不依赖读取时机了：写入这一步确定知道值是什
                            -- 么，等它变成别的值，就等价于「等到回传」；而写入动作本身不会
                            -- 让值偏离自己，所以也不会像旧值基线那样误判成功。
                            local written
                            if kind == "option" then
                                written = (node.on == true) and "true" or "false"
                            else
                                written = tostring(node.value or "")
                            end
                            if K.RUN_BASE then K.RUN_BASE[kind .. "\1" .. k] = written end
                            if mode == "wait" then
                                -- 2) 等待模式：监视某 key 的值变化，直到出现期望值或超时
                                local watchKey = tostring(node.watchKey or "")
                                if watchKey == "" then watchKey = k end  -- 留空则监视刚写入的 key
                                -- 读取当前值：property 为字符串，option 为 "true"/"false"
                                local function readVal()
                                    if kind == "option" then
                                        return rimeGetOption(watchKey) and "true" or "false"
                                    else
                                        return rimeGetProperty(watchKey)
                                    end
                                end
                                -- r27.166 比较统一去掉首尾空白：librime 回传常带换行/空格，
                                -- 逐字比较会把「值其实已经到了」判成没收到。
                                local function eqVal(a, b)
                                    a = tostring(a or ""):match("^%s*(.-)%s*$") or ""
                                    b = tostring(b or ""):match("^%s*(.-)%s*$") or ""
                                    return a == b
                                end
                                local expect = tostring(node.expect or "")
                                local timeout = tonumber(node.timeout) or 5
                                if timeout < 1 then timeout = 1 end
                                -- r27.166 基线取「流程开始时的快照」而不是等待开始那一刻：
                                -- 触发若在上一块、或 librime 响应很快，旧写法读到的基线本身
                                -- 就是结果值，之后任何轮询都「没有变化」→ 收到了结果仍判超时。
                                -- r27.171：监视键 == 本块刚写的键时**同样**要用快照 —— 这个
                                -- 场景恰恰是最常见的「写完 k，等引擎把 k 回传成新值」。
                                -- 快照此时已被上面改写成刚写入的值，是可以信任的基线；写入
                                -- 动作本身不会让值偏离它，所以不会像旧值基线那样秒判成功。
                                local initVal
                                local snap = K.RUN_BASE and K.RUN_BASE[kind .. "\1" .. watchKey]
                                if snap ~= nil then
                                    initVal = snap
                                else
                                    -- 没有快照（单步运行未预采 / 该键不在快照里）只能现读，
                                    -- 此时回到 r27.165 的行为：基线可能已是结果值。
                                    initVal = readVal()
                                end
                                local started = nowMs()
                                local deadline = started + timeout * 1000
                                local changed, finalVal = false, initVal
                                appendLog("  等待 " .. watchKey .. " 变化…（超时 " .. timeout .. "s）")
                                while K.STATE.busy and nowMs() < deadline do
                                    finalVal = readVal()
                                    if expect ~= "" then
                                        -- 指定了期望值：等到值等于期望值（不论初值如何）
                                        if eqVal(finalVal, expect) then changed = true break end
                                    else
                                        -- 未指定期望值：等到值相对流程图起点发生变化
                                        if not eqVal(finalVal, initVal) then changed = true break end
                                    end
                                    setProgressRow(i, string.format("%d/%d  %s\n等待 %s 变化… %.1fs",
                                        i, total, typ, watchKey, (nowMs() - started) / 1000), C.accent)
                                    napMs(200)
                                end
                                -- 收尾再读一次：结果可能刚好落在最后一次轮询之后
                                if not changed then
                                    finalVal = readVal()
                                    if expect ~= "" then
                                        if eqVal(finalVal, expect) then changed = true end
                                    elseif not eqVal(finalVal, initVal) then
                                        changed = true
                                    end
                                end
                                if changed then
                                    stepOk = true
                                    stepMsg = "检测到变化 " .. watchKey .. "=" .. tostring(finalVal)
                                    appendLog("  " .. stepMsg)
                                else
                                    local act = node.timeoutAction or "continue"
                                    stepMsg = "等待 " .. watchKey .. " 超时（" .. timeout .. "s，基线=" .. tostring(initVal)
                                        .. "，当前=" .. tostring(finalVal) .. "）"
                                    if act == "stop" then
                                        stepOk = false
                                        stepMsg = stepMsg .. " → 停止流程"
                                    else
                                        stepOk = true
                                        stepMsg = stepMsg .. " → 继续"
                                    end
                                    appendLog("  " .. stepMsg)
                                end
                            else
                                stepOk = true
                                stepMsg = "设置 " .. kind .. " " .. k .. "=" ..
                                          tostring(kind == "option" and (node.on == true) or (node.value or ""))
                            end
                        elseif not stepOk then
                            -- 已知错误（未知类型）保持原样
                        else
                            stepOk, stepMsg = false, "设置 " .. kind .. " 失败（检查 Rime 是否就绪/已打 property 补丁）"
                        end
                    end

                elseif typ == "同步" or typ == "sync" then
                    local ok, ret = rimeSync()
                    -- r27.169：syncRimeUserData() 返回 true 只代表「同步已启动」。
                    -- librime 里 RimeSyncUserData() → Deployer::StartMaintenance() →
                    -- StartWork(true)，真正的活是 std::async 起的维护线程在跑，
                    -- 函数最后一句 return work_.valid() —— 返回 true 时通常连文件都还没开始拷。
                    -- 「是否真的同步完」只能看维护模式有没有退出：
                    --   Java 侧 queryMaintenanceState() → native is_maintenance_mode()
                    --   → Deployer::IsMaintenanceMode() = maintenance_mode_ && IsWorking()
                    -- 维护期间 native session() 恒返回 0，所以必须等它变成 IDLE 再走下一步，
                    -- 否则下一步（读 property / 上传）必然拿到空结果。
                    -- 注意三态：BUSY=1 / IDLE=0 / UNKNOWN=-1。-1 说明 .so 是旧的，
                    -- 既不能当空闲也不能死等，只能退回定时等待。
                    if ok and ret then
                        local timeout = tonumber(node.syncTimeout) or 120
                        if timeout < 3 then timeout = 3 end
                        local hasApi, busy = rimeMaintenance()
                        local started = nowMs()
                        if hasApi then
                            stepMsg = "同步用户词库中…"
                            while busy and K.STATE.busy and nowMs() < started + timeout * 1000 do
                                setProgressRow(i, string.format("%d/%d  %s\n同步用户词库中… %.0fs",
                                    i, total, typ, (nowMs() - started) / 1000), C.accent)
                                napMs(200)
                                local _, b = rimeMaintenance()
                                busy = b
                            end
                            local elapsed = (nowMs() - started) / 1000
                            if not K.STATE.busy then
                                -- 用户点了停止：不要谎报完成
                                stepOk = false
                                stepMsg = string.format("同步被中止（已有 %.0fs，引擎可能仍在后台同步）", elapsed)
                            elseif busy then
                                -- 到点还在维护：不算致命失败（同步多半仍在跑），但要如实告知
                                stepOk = true
                                stepMsg = string.format("同步仍在进行（已等 %.0fs，超时 %ds 未完成）",
                                    elapsed, timeout)
                            else
                                stepOk = true
                                stepMsg = string.format("同步完成（耗时 %.1fs）", elapsed)
                            end
                        else
                            -- 没有查询接口（旧 APK）→ 退回定时等待，行为与 r27.168 一致
                            stepMsg = "同步用户词库中…（无维护查询接口，按 " .. timeout .. "s 等待）"
                            while K.STATE.busy and nowMs() < started + timeout * 1000 do
                                setProgressRow(i, string.format("%d/%d  %s\n同步用户词库中… %.0fs",
                                    i, total, typ, (nowMs() - started) / 1000), C.accent)
                                napMs(300)
                            end
                            if K.STATE.busy then
                                stepOk = true
                                stepMsg = "同步已提交（无维护查询接口，已等 " .. timeout
                                    .. "s；若下一步失败请升级补丁）"
                            else
                                stepOk = false
                                stepMsg = "同步被中止（无维护查询接口，无法确认是否完成）"
                            end
                        end
                    else
                        stepOk = false
                        stepMsg = "同步未启动（检查 Rime 同步账号配置，或引擎正忙）"
                    end

                elseif typ == "复制文件" then
                    local items = node.items or {}
                    if #items == 0 then
                        stepOk, stepMsg = false, "未配置复制项"
                    else
                        for _, it in ipairs(items) do
                            local src, dst = it:match("^([^|]+)|(.+)$")
                            if not src then stepOk, stepMsg = false, "复制项格式错误：" .. tostring(it) break end
                            src, dst = expandPath(src), expandPath(dst)
                            appendLog("复制 " .. src .. " → " .. dst)
                            local ok, err = copyFile(src, dst)
                            if not ok then stepOk, stepMsg = false, err break end
                        end
                        if stepOk then stepMsg = "复制完成" end
                    end

                elseif typ == "部署" then
                    local ok = rimeDeploy()
                    stepOk, stepMsg = ok, (ok and "部署完成" or "部署失败")

                elseif typ == "主题应用" then
                    local ok, msg = rimeApplyTheme(node.theme)
                    stepOk, stepMsg = ok, msg

                elseif typ == "方案应用" then
                    local ok, msg = rimeApplySchema(node.schema)
                    stepOk, stepMsg = ok, msg

                elseif typ == "函数块" then
                    local ok, msg = runUserCode(node.code, node.delay)
                    local d = tonumber(node.delay) or 0
                    local dsuffix = d > 0 and ("（已延时 " .. tostring(d) .. "ms）") or ""
                    stepOk, stepMsg = ok, (ok and ("函数执行完成" .. dsuffix) or ("函数出错：" .. tostring(msg)))
                end

                if not stepOk then failed = failed + 1 end
                local line = string.format("%d/%d  %s %s  %s", i, total, typ,
                    stepOk and "✓" or "✗", tostring(stepMsg))
                appendLog(string.format("[%d/%d] %s %s：%s", i, total, typ,
                    stepOk and "✓" or "✗", tostring(stepMsg)))
                setProgressRow(i, line, stepOk and C.green or C.red)
                -- 每个块独立的出错策略：配置为 stop 且本步失败 → 中断流程，剩余步骤标记未执行。
                -- 默认（onError 非 stop）保持原有行为：继续下一步。
                if not stepOk and node.onError == "stop" then
                    appendLog("【出错停止】后续步骤未执行")
                    for j = si + 1, total do
                        local nj = steps[j].node
                        setProgressRow(j, string.format("%d/%d  %s  未执行（前序出错）", j, total, nj.type or "?"), C.muted)
                    end
                    break
                end
            end

            K.STATE.busy = false
            K.RUN_BASE = nil
            -- r27.160：把本轮成功传输的 size/mtime 记录落盘，供下次比对跳过未变文件
            pcall(syncSave)
            ui(function()
                if K.ids and K.ids.btnRun then K.ids.btnRun.setText("▶ 执行") end
            end)
            if failed == 0 then
                if isSingle then
                    finishProgressPane("单步运行完成（第 " .. onlyIndex .. " 步）", C.green)
                else
                    local saved, pname = autoSaveFlowOnSuccess()
                    local tail = saved and ("；已回写当前流程[" .. pname .. "]")
                                        or "；当前流程已是最新"
                    finishProgressPane("全部完成（" .. total .. " 步）" .. tail, C.green)
                end
                K.showToast(isSingle and "单步完成 ✓" or "同步完成 ✓")
            else
                finishProgressPane("完成，" .. failed .. " 步失败", C.red)
                K.showToast("完成，有 " .. failed .. " 步失败")
            end
            flow("流程结束，失败 " .. failed .. " 步")
        end
    })
    local okStart, errStart = pcall(function()
        luajava.newInstance("java.lang.Thread", runner).start()
    end)
    if not okStart then
        K.STATE.busy = false
        K.tip("启动失败：" .. tostring(errStart))
    end
end

--=====================================================================
-- 布局：顶部设置按钮行 + 左侧功能块栏 + 右侧流程树 + 底部执行区
--=====================================================================
K.layout = {
    LinearLayout;
    id = "root";
    orientation = "vertical";
    layout_width = "fill";
    layout_height = "fill";
    backgroundColor = C.pageBg;
    -- 顶部：执行按钮 + 一排设置按钮
    { HorizontalScrollView; layout_width = "fill"; layout_height = "wrap";
      { LinearLayout; orientation = "horizontal"; layout_width = "wrap"; layout_height = "wrap"; padding = "6dp";
        { Button; id = "btnRun";     text = "▶ 执行";     textSize = "13sp"; layout_width = "wrap"; layout_height = "36dp"; AllCaps = false; layout_marginRight = "5dp"; };
        { Button; id = "btnSetting"; text = "WebDAV设置"; textSize = "13sp"; layout_width = "wrap"; layout_height = "36dp"; AllCaps = false; layout_marginRight = "5dp"; };
        { Button; id = "btnReset";   text = "流程列表";   textSize = "13sp"; layout_width = "wrap"; layout_height = "36dp"; AllCaps = false; layout_marginRight = "5dp"; };
        { Button; id = "btnBack";    text = "返回";       textSize = "13sp"; layout_width = "wrap"; layout_height = "36dp"; AllCaps = false; };
      }; };
    -- 中部：左功能块栏 + 右流程树
    {
        LinearLayout; orientation = "horizontal"; layout_width = "fill"; layout_height = "0dp"; layout_weight = "1";
        -- 左栏：功能块（固定宽，高度随按钮数量自适应）
        {
            LinearLayout; orientation = "vertical"; layout_width = "104dp"; layout_height = "wrap";
            backgroundColor = C.cardBg; padding = "5dp";
            { TextView; text = "功能块"; textSize = "12sp"; textColor = C.muted; layout_width = "fill"; layout_height = "wrap"; layout_marginBottom = "4dp"; };
            { ScrollView; layout_width = "fill"; layout_height = "wrap";
              { LinearLayout; id = "blockList"; orientation = "vertical"; layout_width = "fill"; layout_height = "wrap"; }; };
        };
        -- 右栏：流程树 / 执行进度（两个面板叠加切换）
        {
            LinearLayout; orientation = "vertical"; layout_width = "0dp"; layout_weight = "1";
            layout_height = "fill"; padding = "6dp";
            { TextView; id = "tvPaneTitle"; text = "流程树（从上到下依次执行）"; textSize = "12sp"; textColor = C.muted;
              layout_width = "fill"; layout_height = "wrap"; layout_marginBottom = "4dp"; };
            -- 右栏内容整体可滚动：流程树面板 / 进度面板 / 提示区依次排列，
            -- 各面板高度随内容自适应（wrap），提示区紧跟当前面板内容，间距固定。
            { ScrollView; layout_width = "fill"; layout_height = "0dp"; layout_weight = "1";
              { LinearLayout; orientation = "vertical"; layout_width = "fill"; layout_height = "wrap"; padding = "2dp";
                -- 流程树面板（高度随节点数自适应）
                { LinearLayout; id = "paneFlow"; orientation = "vertical"; layout_width = "fill"; layout_height = "wrap";
                  { LinearLayout; id = "flowList"; orientation = "vertical"; layout_width = "fill"; layout_height = "wrap"; }; };
                -- 进度面板：返回区紧跟进度列表（高度自适应进度项数量）
                { LinearLayout; id = "paneProgress"; orientation = "vertical"; layout_width = "fill"; layout_height = "wrap";
                  backgroundColor = C.pageBg;
                  { LinearLayout; id = "progressList"; orientation = "vertical"; layout_width = "fill"; layout_height = "wrap"; };
                  { TextView; id = "tvDone"; text = ""; textSize = "13sp"; textColor = C.green;
                    layout_width = "fill"; layout_height = "wrap"; padding = "6dp"; };
                  { Button; id = "btnBackFlow"; text = "返回流程树"; textSize = "13sp";
                    layout_width = "fill"; layout_height = "36dp"; AllCaps = false; };
                };
                -- 提示栏：紧跟当前面板内容、间距固定；高度随内容自适应（多行），超上限可滚动
                { ScrollView; id = "hintScroll"; layout_width = "fill"; layout_height = "wrap";
                  layout_marginTop = "6dp";
                  { TextView; id = "tvHint"; text = "就绪"; textSize = "12sp"; textColor = C.accent;
                    layout_width = "fill"; layout_height = "wrap"; padding = "6dp"; }; };
              };
            };
        };
    };
}
K.okLayout, K.viewLayout = pcall(function() return loadlayout(K.layout, K.ids) end)
if not K.okLayout or K.viewLayout == nil then
    flow("布局错误：" .. tostring(K.viewLayout))
    return nil
end
K.layout = K.viewLayout

local function roundBg(color, radius)
    local gd = GradientDrawable()
    gd.setColor(color)
    gd.setCornerRadius(radius or dp(6))
    return gd
end
-- 递归给弹窗视图树染色，跟随系统明暗（C 表在启动时按 uiMode 计算）。
-- 只处理 EditText / CheckBox（这两类默认无配色）；Button/TextView 已在各处按 C 表设色，绝不覆盖。
-- 【根因修复 r27.149】之前用 getFilters() / getSelectionStart() 判 EditText —— 但它们都是
--   android.widget.TextView 的方法，Button/CheckBox/TextView 全部继承 TextView，也都有这些方法，
--   返回值同样非 nil → 每个按钮都被误判成输入框，背景被覆盖成输入框底色（与弹窗背景几乎同色），
--   这就是"弹窗按钮颜色改了不生效、界限不分明"的真正原因。
--   现在改用 Java 类 isInstance() 精确判定： EditText / CompoundButton 的实例才染色，
--   Button（android.widget.Button）不是 EditText 的实例 → 不会被覆盖，styleDlgButton 的配色得以保留。
--   isInstance 是 Java 层方法，不依赖 getClass().getName() 字符串（本环境后者可能返回 "?"）。
K.clsEditText, K.clsCompoundBtn = nil, nil
pcall(function() K.clsEditText = luajava.bindClass("android.widget.EditText") end)
pcall(function() K.clsCompoundBtn = luajava.bindClass("android.widget.CompoundButton") end)
local function isJavaInstance(v, cls)
    if not cls then return false end
    local r = false
    -- Java.lang.Class.isInstance(Object)：严格 Java 类型判定，Button 不会匹配 EditText。
    -- 点号/冒号两种调用都试一次（不同 luajava 封装对实例方法 self 处理不同），任一成功即可。
    pcall(function() r = cls.isInstance(v) and true or false end)
    if not r then pcall(function() r = cls:isInstance(v) and true or false end) end
    return r
end
K.styleDialogTree = nil
K.styleDialogTree = function(v)
    if not v then return end
    local isEdit = isJavaInstance(v, K.clsEditText)
    local isCheck = (not isEdit) and isJavaInstance(v, K.clsCompoundBtn)
    if isEdit then
        pcall(function() v.setTextColor(C.ink) end)
        pcall(function() v.setHintTextColor(C.hint) end)
        pcall(function() v.setBackground(roundBg(K.深色 and 0xFF2B3038 or 0xFFF0F2F5, dp(4))) end)
    elseif isCheck then
        pcall(function() v.setTextColor(C.ink) end)
    end
    local cnt = 0
    pcall(function() cnt = v.getChildCount() or 0 end)
    if type(cnt) == "number" and cnt >= 0 then
        for i = 0, cnt - 1 do
            pcall(function()
                local c = v.getChildAt(i)
                if c then K.styleDialogTree(c) end
            end)
        end
    end
end
local function applyButtonStyles()
    local names = { "btnSetting", "btnReset", "btnBack" }
    for _, name in ipairs(names) do
        local b = K.ids[name]
        if b then
            pcall(function()
                b.setBackground(roundBg(C.btnBg, dp(6)))
                b.setTextColor(name == "btnSetting" and C.accent or C.btnInk)
                b.setAllCaps(false)
                b.setMinHeight(0)
            end)
        end
    end
    -- 顶部执行按钮：醒目蓝底白字
    if K.ids.btnRun then
        pcall(function()
            K.ids.btnRun.setBackground(roundBg(C.accent, dp(6)))
            K.ids.btnRun.setTextColor(C.white)
            K.ids.btnRun.setAllCaps(false)
            K.ids.btnRun.setMinHeight(0)
            K.ids.btnRun.setMinWidth(0)
        end)
    end
    -- 返回流程树按钮
    if K.ids.btnBackFlow then
        pcall(function()
            K.ids.btnBackFlow.setBackground(roundBg(C.btnBg, dp(6)))
            K.ids.btnBackFlow.setTextColor(C.accent)
            K.ids.btnBackFlow.setAllCaps(false)
            K.ids.btnBackFlow.setMinHeight(0)
        end)
    end
end
pcall(applyButtonStyles)
-- 提示区：位于右栏滚动容器内、紧跟流程/进度内容，高度完全随文字自适应（多行），
-- 整体由外层 ScrollView 统一滚动，不再单独设高度上限/内层滚动。
pcall(function()
    if K.ids.tvHint then K.ids.tvHint.setSingleLine(false) end
end)
-- 初始隐藏进度面板
pcall(function()
    if K.ids.paneProgress then K.ids.paneProgress.setVisibility(8) end
    if K.ids.btnBackFlow then K.ids.btnBackFlow.setVisibility(8) end
end)

--=====================================================================
-- ACTIONS：流程树节点操作回调（renderFlow 定义时这些尚未定义，先占位）
--=====================================================================
-- ACTIONS：流程树节点操作回调（renderFlow 定义时这些尚未定义，先占位）
--=====================================================================
K.ACTIONS = {}
local function styleMini(btn, color)
    pcall(function()
        btn.setBackground(roundBg(C.btnBg, dp(4)))
        btn.setTextColor(color or C.btnInk)
        btn.setAllCaps(false)
        btn.setMinHeight(0)
        btn.setMinimumWidth(0)
        btn.setTextSize(12)
    end)
    return btn
end
-- 描边圆角背景（用于弹窗次按钮，界限更分明）
local function roundBgStroke(bg, line, radius, strokeW)
    local gd = GradientDrawable()
    gd.setColor(bg)
    gd.setCornerRadius(radius or dp(6))
    gd.setStroke(strokeW or dp(1), line)
    return gd
end
-- 弹窗按钮统一样式：primary=实心蓝底白字；次按钮=实心灰底+描边，与弹窗背景明显区分
local function styleDlgButton(btn, primary, textColor)
    pcall(function()
        if primary then
            btn.setBackground(roundBg(C.dlgPrimaryBg, dp(6)))
            btn.setTextColor(C.dlgPrimaryInk)
        else
            btn.setBackground(roundBgStroke(C.dlgBtnBg, C.dlgBtnLine, dp(6), dp(1)))
            btn.setTextColor(textColor or C.dlgBtnInk)
        end
        btn.setAllCaps(false)
        btn.setTextSize(13)
        btn.setMinHeight(dp(36))
    end)
    return btn
end

--=====================================================================
-- 弹窗辅助
--=====================================================================
local function openDialog(host, onDismiss)
    local dlg = LuaDialog(activity)
    -- 弹窗配色跟随系统：给容器背景与内部输入框/复选框统一染色
    pcall(function() host.setBackgroundColor(C.cardBg) end)
    pcall(function() K.styleDialogTree(host) end)
    dlg.setView(host)
    pcall(function()
        local window = dlg.getWindow()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        pcall(function()
            local cd = luajava.newInstance("android.graphics.drawable.ColorDrawable", C.cardBg)
            window.setBackgroundDrawable(cd)
        end)
    end)
    dlg.setOnDismissListener(luajava.createProxy("android.content.DialogInterface$OnDismissListener", {
        onDismiss = function(d)
            if onDismiss then pcall(onDismiss) end
        end
    }))
    dlg.show()
    return dlg
end
-- 文本框统一样式与边距：hint 虚化 + 控件之间留白
local function editParams(height)
    local p = LinearLayout.LayoutParams(-1, height or -2)
    pcall(function() p.setMargins(0, 0, 0, dp(6)) end)   -- 下方留白，文本框之间不挤在一起
    return p
end
local function styleHint(et)
    pcall(function() et.setHintTextColor(C.hint) end)   -- 提示文字虚化（不依赖 styleDialogTree）
end
local function mkField(host, hint, val, password)
    local et = EditText(activity)
    et.setHint(hint)
    et.setText(val or "")
    et.setTextSize(14)
    if password then et.setInputType(129) end
    et.setSingleLine(true)
    styleHint(et)
    host.addView(et, editParams(-2))
    return et
end
local function mkLabel(host, text, color)
    local tv = TextView(activity)
    tv.setText(text)
    tv.setTextSize(12)
    tv.setTextColor(color or C.muted)
    host.addView(tv, LinearLayout.LayoutParams(-1, -2))
    return tv
end
-- 目录快捷按钮行：按钮直接显示"目录类别名"，点击把对应符号写入 target(EditText) 光标处
--   显示名 = 用户看到的类别；写入值 = 仍是可被 expandPath 展开的符号（保证展开逻辑不变）
K.PATH_CHIPS = {
    { show = "Rime目录", sym = "~" },
    { show = "存储卡",   sym = "@sd/" },
    { show = "文档",     sym = "@doc/" },
    { show = "下载",     sym = "@dl/" },
    { show = "缓存",     sym = "@cache/" },
    { show = "私有files", sym = "@files/" },
    { show = "同步",     sym = "@sync/" },
    { show = "Lua",      sym = "@lua/" },
    { show = "主题",     sym = "@themes/" },
}
local function mkPathChips(host, target)
    mkLabel(host, "常用目录（点击写入光标处）：", C.muted)
    local sv = HorizontalScrollView(activity)
    local row = LinearLayout(activity)
    row.setOrientation(LinearLayout.HORIZONTAL)
    sv.addView(row, LinearLayout.LayoutParams(-1, -2))
    for _, chip in ipairs(K.PATH_CHIPS) do
        local b = Button(activity)
        b.setText(chip.show)
        styleDlgButton(b, false, C.accent)
        b.setLayoutParams(LinearLayout.LayoutParams(-2, -2))
        b.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    local sym = chip.sym
                    local cur = tostring(target.getText())
                    local s = target.getSelectionStart()
                    local e = target.getSelectionEnd()
                    if s == nil or s < 0 then s = #cur end
                    if e == nil or e < 0 then e = s end
                    target.setText(cur:sub(1, s) .. sym .. cur:sub(e + 1))
                    target.setSelection(s + #sym)
                    target.requestFocus()
                    setHint("已写入 " .. chip.show .. "（" .. sym .. "）")
                end)
            end
        }))
        row.addView(b)
    end
    host.addView(sv, LinearLayout.LayoutParams(-1, -2))
end
-- 可点选列表：把 items 渲染成一行行 TextView，点击后写入 target(EditText) 并刷新提示
local function mkPickList(host, items, target, tipText)
    local sv = ScrollView(activity)
    local box = LinearLayout(activity)
    box.setOrientation(LinearLayout.VERTICAL)
    if #items == 0 then
        local empty = TextView(activity)
        empty.setText(tipText or "（无）")
        empty.setTextSize(12); empty.setTextColor(C.muted)
        box.addView(empty, LinearLayout.LayoutParams(-1, -2))
    else
        for _, item in ipairs(items) do
            -- item 可为字符串，或 {label=显示名, value=填入值}
            local label, val
            if type(item) == "table" then
                label = tostring(item.label or item.value or "")
                val = tostring(item.value or item.label or "")
            else
                label = tostring(item); val = label
            end
            local row = TextView(activity)
            row.setText("  " .. label)
            row.setTextSize(14); row.setTextColor(C.ink)
            row.setPadding(dp(8), dp(6), dp(8), dp(6))
            row.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
                onClick = function()
                    pcall(function()
                        target.setText(val)
                        setHint("已选择：" .. label)
                    end)
                end
            }))
            box.addView(row, LinearLayout.LayoutParams(-1, -2))
        end
    end
    sv.addView(box, LinearLayout.LayoutParams(-1, dp(160)))
    host.addView(sv, LinearLayout.LayoutParams(-1, -2))
    return sv
end
-- 方案选择器：单层列出当前引擎可用方案（native 优先、文件扫描兜底），点方案写入 target。
-- 已去掉方案组选择：其它方案组的方案无法用 selectRimeSchema 切换，列出来也无意义。
local function mkSchemaPicker(host, target)
    mkLabel(host, "点选已有方案：", C.accent)
    mkPickList(host, listSchemas(), target, "（未扫描到方案，可手动填写）")
end
local function mkButtons(host, saveLabel, addJoin)
    local bar = LinearLayout(activity)
    bar.setOrientation(LinearLayout.HORIZONTAL)
    local bCancel = Button(activity); bCancel.setText("取消"); styleDlgButton(bCancel, false)
    local bSave = Button(activity); bSave.setText(saveLabel or "确定"); styleDlgButton(bSave, true)
    if addJoin then
        local bar2 = LinearLayout(activity)
        bar2.setOrientation(LinearLayout.HORIZONTAL)
        bSave.setLayoutParams(LinearLayout.LayoutParams(0, -2, 1))
        bCancel.setLayoutParams(LinearLayout.LayoutParams(0, -2, 1))
        bar2.addView(bSave); bar2.addView(bCancel)
        host.addView(bar2, LinearLayout.LayoutParams(-1, -2))
    else
        bar.addView(bCancel, LinearLayout.LayoutParams(0, -2, 1))
        bar.addView(bSave, LinearLayout.LayoutParams(0, -2, 1))
        host.addView(bar, LinearLayout.LayoutParams(-1, -2))
    end
    return bSave, bCancel
end

-- 通用「出错策略」复选框：出错后停止流程 / 继续下一步。
-- 返回 getter 函数，供各表单分支的 doAdd/doSave 集中读取注入 onError 字段。
local function mkErrorPolicy(host, initialStop)
    local cb = CheckBox(activity)
    cb.setText("出错则停止流程（不勾=继续下一步）")
    cb.setTextSize(13)
    cb.setTextColor(C.muted)
    cb.setChecked(initialStop == true)
    host.addView(cb, LinearLayout.LayoutParams(-1, -2))
    return function() return cb.isChecked() and "stop" or "continue" end
end

--=====================================================================
-- WebDAV 设置弹窗
--=====================================================================
local function showSettings()
    local host = LinearLayout(activity)
    local gen = { n = 0 }   -- 配置版本号：保存后自增，避免测试结果回写覆盖已保存配置
    -- 控件引用集中放表里：Trime 的 LuaJ++ 有「同一函数内 local 变量累计 200」的硬上限，
    -- 这个弹窗控件多，逐个用 local 会顶到上限（报 load ... NullPointerException）。
    local V = {}
    host.setOrientation(LinearLayout.VERTICAL)
    host.setPadding(dp(16), dp(12), dp(16), dp(8))
    V.eUrl  = mkField(host, "WebDAV URL（如 https://host:5006/输入法/）", K.CFG.url)
    V.cbHeader = CheckBox(activity)
    V.cbHeader.setText("用完整 Authorization 头（不勾则用用户名+密码）")
    V.cbHeader.setTextSize(13)
    V.cbHeader.setChecked(K.CFG.authMode == "header")
    host.addView(V.cbHeader, LinearLayout.LayoutParams(-1, -2))
    V.eUser = mkField(host, "用户名", K.CFG.user)
    V.ePass = mkField(host, "密码", K.CFG.pass, true)
    V.eRaw  = mkField(host, "完整 Authorization（如 Basic xxx=）", K.CFG.authRaw)
    V.eProxy= mkField(host, "代理（留空=直连）", K.CFG.proxy)
    V.cbEncode = CheckBox(activity)
    V.cbEncode.setText("URL 中文路径转码（服务端按原始中文匹配则取消）")
    V.cbEncode.setTextSize(13)
    V.cbEncode.setChecked(K.CFG.encode)
    host.addView(V.cbEncode, LinearLayout.LayoutParams(-1, -2))

    -- r27.160：上传/下载前比对，未变的文件直接跳过（大小 + 修改时间 + 上次同步记录）
    V.cbSkip = CheckBox(activity)
    V.cbSkip.setText("跳过未变文件（按大小+修改时间比对，服务端需支持 PROPFIND 属性）")
    V.cbSkip.setTextSize(13)
    V.cbSkip.setChecked(K.CFG.skipUnchanged)
    host.addView(V.cbSkip, LinearLayout.LayoutParams(-1, -2))

    -- 测试连通性：用弹窗里当前填的值（不落盘）发 PROPFIND 到根 URL
    V.bTest = Button(activity)
    V.bTest.setText("测试连通性"); styleDlgButton(V.bTest, false, C.accent)
    host.addView(V.bTest, LinearLayout.LayoutParams(-1, dp(36)))
    V.tvTest = TextView(activity)
    V.tvTest.setText("测试结果：未测试"); V.tvTest.setTextSize(12); V.tvTest.setTextColor(C.muted)
    host.addView(V.tvTest, LinearLayout.LayoutParams(-1, -2))

    V.bSave, V.bCancel = mkButtons(host, "保存", false)
    V.dlg = openDialog(host)

    V.bTest.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
        onClick = function()
            pcall(function()
                -- 备份当前 CFG，套用弹窗里的值到内存（测试后恢复，不落盘）
                local backup = {}
                for _, k in ipairs({ "url", "authMode", "user", "pass", "authRaw", "proxy", "encode" }) do
                    backup[k] = K.CFG[k]
                end
                K.CFG.url = tostring(V.eUrl.getText()):match("^%s*(.-)%s*$") or ""
                K.CFG.authMode = V.cbHeader.isChecked() and "header" or "basic"
                K.CFG.user = tostring(V.eUser.getText())
                K.CFG.pass = tostring(V.ePass.getText())
                K.CFG.authRaw = tostring(V.eRaw.getText())
                K.CFG.proxy = tostring(V.eProxy.getText())
                K.CFG.encode = V.cbEncode.isChecked()
                if K.CFG.url == "" then
                    ui(function() V.tvTest.setText("测试结果：请先填写 URL"); V.tvTest.setTextColor(C.red) end)
                    for k, v in pairs(backup) do K.CFG[k] = v end
                    return
                end
                local target = encode_url(joinUrl(K.CFG.url, ""))
                ui(function() V.tvTest.setText("测试结果：正在连接…"); V.tvTest.setTextColor(C.accent) end)
                local myGen = gen.n
                local runner = luajava.createProxy("java.lang.Runnable", {
                    run = function()
                        -- 先用 GET 探测（与实际下载同法，最能反映真实同步能力）；
                        -- 不通再回退 PROPFIND（部分服务器禁 GET 根路径但允许 PROPFIND）。
                        local ok, code, msg = probeGet(target)
                        if not ok then
                            -- 用原始 Socket 的 PROPFIND（不依赖 setRequestMethod，避免异常）
                            local ok2, code2, msg2 = propfind(target)
                            if ok2 then ok, code, msg = true, code2, msg2 end
                        end
                        ui(function()
                            for k, v in pairs(backup) do
                                if gen.n == myGen then K.CFG[k] = v end
                            end
                            if ok then
                                -- 401/403 也算服务器可达，但用橙色提示凭据问题
                                if code == 401 or code == 403 then
                                    V.tvTest.setText("测试结果：" .. tostring(msg))
                                    V.tvTest.setTextColor(0xFFFFA500)
                                else
                                    V.tvTest.setText("测试结果：连通正常（HTTP " .. tostring(code) .. "）")
                                    V.tvTest.setTextColor(C.green)
                                end
                                setHint("WebDAV " .. tostring(msg))
                            else
                                V.tvTest.setText("测试结果：失败（" .. tostring(msg) .. "）")
                                V.tvTest.setTextColor(C.red)
                                setHint("WebDAV 连通失败：" .. tostring(msg))
                            end
                        end)
                    end
                })
                local okStart = pcall(function()
                    luajava.newInstance("java.lang.Thread", runner).start()
                end)
                if not okStart then
                    for k, v in pairs(backup) do K.CFG[k] = v end
                    ui(function() V.tvTest.setText("测试结果：无法启动测试"); V.tvTest.setTextColor(C.red) end)
                end
            end)
        end
    }))

    V.bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
        onClick = function()
            pcall(function()
                gen.n = gen.n + 1
                K.CFG.url = tostring(V.eUrl.getText()):match("^%s*(.-)%s*$") or ""
                K.CFG.authMode = V.cbHeader.isChecked() and "header" or "basic"
                K.CFG.user = tostring(V.eUser.getText())
                K.CFG.pass = tostring(V.ePass.getText())
                K.CFG.authRaw = tostring(V.eRaw.getText())
                K.CFG.proxy = tostring(V.eProxy.getText())
                K.CFG.encode = V.cbEncode.isChecked()
                K.CFG.skipUnchanged = V.cbSkip.isChecked()
                cfgSet("url", K.CFG.url)
                cfgSet("authMode", K.CFG.authMode)
                cfgSet("user", K.CFG.user)
                cfgSet("pass", K.CFG.pass)
                cfgSet("authRaw", K.CFG.authRaw)
                cfgSet("proxy", K.CFG.proxy)
                cfgSet("encode", K.CFG.encode and "1" or "0")
                cfgSet("skipUnchanged", K.CFG.skipUnchanged and "1" or "0")
                K.tip("WebDAV 设置已保存")
            end)
            pcall(function() V.dlg.dismiss() end)
        end
    }))
    V.bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
        onClick = function() pcall(function() V.dlg.dismiss() end) end
    }))
end

--=====================================================================
-- 流程列表弹窗：内含默认流程 + 已保存的历史流程，点击加载
-- 提供【保存当前为新流程】【删除选中流程】
--=====================================================================
local function showFlowList()
    local V = {}   -- 控件/状态集中放表里：规避 LuaJ++ 单函数 200 个 local 的上限
    local host = LinearLayout(activity)
    host.setOrientation(LinearLayout.VERTICAL)
    host.setPadding(dp(16), dp(12), dp(16), dp(8))
    mkLabel(host, "流程列表（点选加载；当前：" .. (K.CUR_FLOW_NAME ~= "" and K.CUR_FLOW_NAME or "未命名") .. "）", C.accent)

    V.sv = ScrollView(activity)
    V.list = LinearLayout(activity)
    V.list.setOrientation(LinearLayout.VERTICAL)
    V.sv.addView(V.list, LinearLayout.LayoutParams(-1, dp(260)))
    host.addView(V.sv, LinearLayout.LayoutParams(-1, -2))

    V.selected = { name = K.CUR_FLOW_NAME }
    V.dlgH = { dlg = nil }

    local function rebuild()
        pcall(function() V.list.removeAllViews() end)
        local names = {}
        for k, _ in pairs(K.PROFILES) do names[#names + 1] = k end
        table.sort(names)
        for _, name in ipairs(names) do
            local row = LinearLayout(activity)
            row.setOrientation(LinearLayout.HORIZONTAL)
            row.setGravity(Gravity.CENTER_VERTICAL)
            local label = TextView(activity)
            local isCur = (name == V.selected.name)
            label.setText((isCur and "◉ " or "○ ") .. name ..
                          (name == "默认流程" and "（内置）" or ""))
            label.setTextSize(14)
            label.setTextColor(isCur and C.accent or C.ink)
            label.setLayoutParams(LinearLayout.LayoutParams(0, dp(38), 1))
            label.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
                onClick = function()
                    pcall(function()
                        local src = K.PROFILES[name]
                        local clone = {}
                        for i, nd in ipairs(src or {}) do clone[i] = nd end
                        K.FLOW = clone
                        V.selected.name = name
                        K.CUR_FLOW_NAME = name
                        cfgSet("flow_current_name", name)
                        saveFlow(K.FLOW); K.renderFlow(); rebuild()
                        K.tip("已加载流程：" .. name)
                    end)
                end
            }))
            row.addView(label)
            if name ~= "默认流程" then
                local del = TextView(activity)
                del.setText("✕"); del.setTextSize(15); del.setTextColor(C.red)
                del.setGravity(Gravity.CENTER)
                del.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
                    onClick = function()
                        pcall(function()
                            K.PROFILES[name] = nil
                            saveProfiles(K.PROFILES)
                            if V.selected.name == name then V.selected.name = "默认流程" end
                            -- 删除的是当前流程：切回默认流程，避免下次执行成功又把它重建
                            if K.CUR_FLOW_NAME == name then
                                K.CUR_FLOW_NAME = "默认流程"
                                cfgSet("flow_current_name", "默认流程")
                            end
                            rebuild()
                            K.tip("已删除流程：" .. name)
                        end)
                    end
                }))
                row.addView(del, LinearLayout.LayoutParams(dp(36), dp(36)))
            end
            V.list.addView(row, LinearLayout.LayoutParams(-1, -2))
        end
    end

    V.eName = mkField(host, "新流程名称", "")
    V.bar = LinearLayout(activity)
    V.bar.setOrientation(LinearLayout.HORIZONTAL)
    V.bSave = Button(activity); V.bSave.setText("保存当前为新流程"); styleDlgButton(V.bSave, true)
    V.bClose = Button(activity); V.bClose.setText("关闭"); styleDlgButton(V.bClose, false)
    V.bSave.setLayoutParams(LinearLayout.LayoutParams(0, -2, 1))
    V.bClose.setLayoutParams(LinearLayout.LayoutParams(0, -2, 1))
    V.bar.addView(V.bSave); V.bar.addView(V.bClose)
    host.addView(V.bar, LinearLayout.LayoutParams(-1, -2))

    V.dlg = openDialog(host)
    V.dlgH.dlg = V.dlg
    rebuild()
    V.bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
        onClick = function()
            pcall(function()
                local n = tostring(V.eName.getText()):match("^%s*(.-)%s*$") or ""
                if n == "" then K.tip("请填写流程名称") return end
                if n == "默认流程" then K.tip("默认流程为内置，请换名称") return end
                local clone = {}
                for i, nd in ipairs(K.FLOW) do clone[i] = nd end
                K.PROFILES[n] = clone
                saveProfiles(K.PROFILES)
                V.selected.name = n
                K.CUR_FLOW_NAME = n
                cfgSet("flow_current_name", n)
                V.eName.setText("")
                rebuild()
                K.tip("已保存流程：" .. n)
            end)
        end
    }))
    V.bClose.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
        onClick = function() pcall(function() V.dlg.dismiss() end) end
    }))
end

--=====================================================================
-- 功能块编辑弹窗（左侧点功能块 → 编辑 → 点"加入"→ 追加到右侧流程树）
-- 同一功能块可反复编辑、多次加入
--=====================================================================
local function editBlock(typ)
    local host = LinearLayout(activity)
    host.setOrientation(LinearLayout.VERTICAL)
    host.setPadding(dp(16), dp(12), dp(16), dp(8))
    mkLabel(host, "编辑功能块：" .. typ .. "（编辑完点【加入流程】）", K.BLOCK_COLOR[typ] or C.ink)

    -- 出错策略：各表单分支用 mkErrorPolicy 覆盖此 getter，doAdd 集中注入 onError 字段
    local errPolicy = function() return "continue" end
    local function doAdd(nn)
        nn.onError = errPolicy()
        K.FLOW[#K.FLOW + 1] = nn
        K.STATE.selected = #K.FLOW
        saveFlow(K.FLOW); K.renderFlow()
        K.tip("已加入流程树：" .. typ .. "（共 " .. #K.FLOW .. " 步）")
    end

    if typ == "下载" or typ == "上传" or typ == "复制文件" then
        local hint = typ == "下载" and "本地路径|远端路径（每行一条）\n远端是文件夹则自动整目录下载（远端路径以 / 结尾更明确）"
                  or (typ == "上传" and "本地路径|远端路径（每行一条）\n本地是文件夹则自动整目录上传"
                  or "源路径|目标路径（每行一条，~ 表示 rime 目录）")
        local et = EditText(activity)
        et.setHint(hint); et.setTextSize(13); et.setGravity(Gravity.TOP)
        styleHint(et)
        host.addView(et, editParams(dp(140)))
        mkPathChips(host, et)
        errPolicy = mkErrorPolicy(host, false)
        local bAdd, bCancel = mkButtons(host, "加入流程", true)
        local dlg = openDialog(host)
        bAdd.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    local raw = tostring(et.getText())
                    local items = {}
                    for line in raw:gmatch("[^\r\n]+") do
                        line = line:match("^%s*(.-)%s*$") or ""
                        if line ~= "" then items[#items + 1] = line end
                    end
                    doAdd({ type = typ, items = items })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
        return
    end

    if typ == "librime交互" then
        local cbOption = CheckBox(activity)
        cbOption.setText("勾选=option（否则=property）")
        cbOption.setTextSize(13)
        host.addView(cbOption, LinearLayout.LayoutParams(-1, -2))
        local cbOn = CheckBox(activity)
        cbOn.setText("option 值 = true（不勾=false）")
        cbOn.setTextSize(13)
        host.addView(cbOn, LinearLayout.LayoutParams(-1, -2))
        local eKey = mkField(host, "键名（如 trime_action / ascii_mode）", "")
        local eVal = mkField(host, "写入值（property 用；option 见上勾选）", "")
        local cbWait = CheckBox(activity)
        cbWait.setText("写入后等待变化（接收 librime 回传）")
        cbWait.setTextSize(13); cbWait.setTextColor(C.accent)
        host.addView(cbWait, LinearLayout.LayoutParams(-1, -2))
        mkLabel(host, "—— 以下为等待参数（勾选等待才生效）——", C.muted)
        local eWatch = mkField(host, "监视键（留空=同上面的键名）", "")
        local eExpect = mkField(host, "期望值（留空=任意变化即可）", "")
        local eTimeout = mkField(host, "超时秒数（默认 5）", "5")
        eTimeout.setInputType(2)  -- TYPE_CLASS_NUMBER
        local cbStop = CheckBox(activity)
        cbStop.setText("超时则停止流程（不勾=超时继续）")
        cbStop.setTextSize(13)
        host.addView(cbStop, LinearLayout.LayoutParams(-1, -2))
        errPolicy = mkErrorPolicy(host, false)
        local bAdd, bCancel = mkButtons(host, "加入流程", true)
        local dlg = openDialog(host)
        bAdd.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    doAdd({
                        type = typ,
                        kind = cbOption.isChecked() and "option" or "property",
                        key = tostring(eKey.getText()),
                        value = tostring(eVal.getText()),
                        on = cbOn.isChecked(),
                        mode = cbWait.isChecked() and "wait" or "set",
                        watchKey = tostring(eWatch.getText()),
                        expect = tostring(eExpect.getText()),
                        timeout = tonumber(tostring(eTimeout.getText())) or 5,
                        timeoutAction = cbStop.isChecked() and "stop" or "continue",
                    })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
        return
    end

    if typ == "主题应用" then
        mkLabel(host, "留空=重应用当前主题（直接调用，立即生效）", C.muted)
        local eTheme = mkField(host, "主题名（可选，如 trime）", "")
        mkLabel(host, "点选已有主题：", C.accent)
        mkPickList(host, listThemes(), eTheme, "（未扫描到主题，可手动填写）")
        errPolicy = mkErrorPolicy(host, false)
        local bAdd, bCancel = mkButtons(host, "加入流程", true)
        local dlg = openDialog(host)
        bAdd.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    doAdd({ type = typ, theme = tostring(eTheme.getText()):match("^%s*(.-)%s*$") or "" })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
        return
    end

    if typ == "方案应用" then
        mkLabel(host, "留空=应用当前方案（即时切换）", C.muted)
        local eSchema = mkField(host, "方案 id（可选，如 rime）", "")
        mkSchemaPicker(host, eSchema)
        errPolicy = mkErrorPolicy(host, false)
        local bAdd, bCancel = mkButtons(host, "加入流程", true)
        local dlg = openDialog(host)
        bAdd.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    doAdd({ type = typ, schema = tostring(eSchema.getText()):match("^%s*(.-)%s*$") or "" })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
        return
    end

    if typ == "函数块" then
        mkLabel(host, "直接写 Lua 代码（默认已用 pcall 包裹）；可用 WD.log / WD.toast / WD.sleep / WD.rime 等", C.muted)
        local et = EditText(activity)
        et.setHint("-- 在这里写函数代码，出错不会中断流程")
        et.setText("local ok, err = pcall(function()\n  WD.log('hello from WebDAV')\n  WD.toast('函数块执行')\nend)\nif not ok then WD.log('出错：' .. tostring(err)) end")
        et.setTextSize(13); et.setGravity(Gravity.TOP)
        styleHint(et)
        host.addView(et, editParams(dp(180)))
        local etDelay = mkField(host, "执行后延时（毫秒），如 500", "0")
        etDelay.setInputType(2)  -- TYPE_CLASS_NUMBER
        errPolicy = mkErrorPolicy(host, false)
        local bAdd, bCancel = mkButtons(host, "加入流程", true)
        local dlg = openDialog(host)
        bAdd.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    doAdd({ type = typ, code = tostring(et.getText()), delay = tostring(etDelay.getText()) })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
        return
    end

    -- 同步 / 部署：无参数，直接加入（仍可配置出错策略）
    errPolicy = mkErrorPolicy(host, false)
    local bAdd, bCancel = mkButtons(host, "加入流程", true)
    local dlg = openDialog(host)
    bAdd.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
        onClick = function()
            pcall(function() doAdd({ type = typ }) end)
            pcall(function() dlg.dismiss() end)
        end
    }))
    bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
        onClick = function() pcall(function() dlg.dismiss() end) end
    }))
end

--=====================================================================
-- 左侧功能块栏渲染
--=====================================================================
local function renderBlocks()
    ui(function()
        if not K.ids or not K.ids.blockList then return end
        K.ids.blockList.removeAllViews()
        for _, t in ipairs(K.BLOCK_LIST) do
            local b = Button(activity)
            b.setText("＋ " .. t)
            b.setTextSize(12)
            styleMini(b, K.BLOCK_COLOR[t] or C.ink)
            -- 文字左对齐并垂直居中；减小上下左右内边距，让功能块更紧凑
            pcall(function()
                b.setGravity(Gravity.LEFT + Gravity.CENTER_VERTICAL)
                b.setPadding(dp(8), dp(2), dp(4), dp(2))
            end)
            b.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
                onClick = function() pcall(function() editBlock(t) end) end
            }))
            K.ids.blockList.addView(b, LinearLayout.LayoutParams(-1, dp(34)))
            local gap = TextView(activity); gap.setText("")
            K.ids.blockList.addView(gap, LinearLayout.LayoutParams(-1, dp(4)))
        end
    end)
end

--=====================================================================
-- 流程树渲染（右侧：点节点即编辑；右侧图标 ↑上移 / ↓下移 / ✕删除）
--=====================================================================
local function nodeSummary(n)
    local typ = n.type or "?"
    if typ == "下载" then
        return "下载 " .. #(n.items or {}) .. " 项"
    elseif typ == "上传" then
        return "上传 " .. #(n.items or {}) .. " 项"
    elseif typ == "librime交互" then
        local base = (n.kind or "property") .. " " .. tostring(n.key or "") .. "=" ..
                     tostring(n.kind == "option" and tostring(n.on == true) or (n.value or ""))
        if n.mode == "wait" then
            local wk = (n.watchKey ~= "" and n.watchKey) or n.key or ""
            local ex = (n.expect and n.expect ~= "") and ("=" .. n.expect) or "变化"
            return base .. " → 等待 " .. tostring(wk) .. tostring(ex) ..
                   " (" .. tostring(n.timeout or 5) .. "s/" ..
                   (n.timeoutAction == "stop" and "停" or "续") .. ")"
        end
        return base
    elseif typ == "同步" or typ == "sync" then
        return "同步 (最长等 " .. tostring(n.syncTimeout or 120) .. "s)"
    elseif typ == "复制文件" then
        return "复制 " .. #(n.items or {}) .. " 项"
    elseif typ == "主题应用" then
        local t = tostring(n.theme or "")
        return "主题 " .. (t ~= "" and t or "当前")
    elseif typ == "方案应用" then
        local s = tostring(n.schema or "")
        return "方案 " .. (s ~= "" and s or "当前")
    elseif typ == "函数块" then
        local c = tostring(n.code or "")
        if #c > 24 then c = c:sub(1, 24) .. "…" end
        local d = tonumber(n.delay) or 0
        local ds = d > 0 and (" [延时" .. tostring(d) .. "ms]") or ""
        return (c:gsub("\n", " ")) .. ds
    else
        return typ
    end
end

K.renderFlow = function()
    ui(function()
        if not K.ids or not K.ids.flowList then return end
        K.ids.flowList.removeAllViews()
        for i, n in ipairs(K.FLOW) do
            local color = K.BLOCK_COLOR[n.type] or C.muted
            -- 卡片：左=可点击的信息区（点它即编辑），右=图标操作区
            local card = LinearLayout(activity)
            card.setOrientation(LinearLayout.HORIZONTAL)
            card.setGravity(Gravity.CENTER_VERTICAL)
            pcall(function()
                card.setBackground(roundBg(K.深色 and 0xFF21262D or 0xFFFFFFFF, dp(8)))
                card.setPadding(dp(8), dp(8), dp(8), dp(8))
            end)

            -- 左侧信息区：序号 + 色块 + 类型名 + 摘要（weight=1），点击＝编辑
            local info = LinearLayout(activity)
            info.setOrientation(LinearLayout.HORIZONTAL)
            info.setGravity(Gravity.CENTER_VERTICAL)
            local idx = TextView(activity)
            idx.setText(string.format("%d", i)); idx.setTextSize(12); idx.setTextColor(C.muted)
            idx.setLayoutParams(LinearLayout.LayoutParams(dp(20), -2))
            local mark = TextView(activity)
            mark.setText("■"); mark.setTextSize(13); mark.setTextColor(color)
            mark.setLayoutParams(LinearLayout.LayoutParams(dp(18), -2))
            local title = TextView(activity)
            local sum = nodeSummary(n)
            if n.onError == "stop" then sum = sum .. " [出错停]" end
            title.setText((n.type or "?") .. " · " .. sum)
            title.setTextSize(13); title.setTextColor(color)
            title.setLayoutParams(LinearLayout.LayoutParams(0, -2, 1))
            info.addView(idx); info.addView(mark); info.addView(title)
            info.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
                onClick = function() pcall(K.ACTIONS.edit, i) end
            }))
            card.addView(info, LinearLayout.LayoutParams(0, -2, 1))

            -- 右侧图标区：▶ 单步运行 / ↑ 上移 / ↓ 下移 / ✕ 删除
            local function mkIcon(label, cb, clr)
                local t = TextView(activity)
                t.setText(label); t.setTextSize(15); t.setTextColor(clr or C.btnInk)
                t.setGravity(Gravity.CENTER)
                pcall(function()
                    t.setBackground(roundBg(C.btnBg, dp(5)))
                    t.setMinWidth(0); t.setMinimumWidth(0); t.setMinHeight(0)
                end)
                t.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
                    onClick = function() pcall(cb, i) end
                }))
                local p = LinearLayout.LayoutParams(dp(30), dp(30))
                p.setMargins(dp(3), 0, 0, 0)
                return t, p
            end
            do
                local t, p = mkIcon("▶", K.ACTIONS.runOne, C.green)
                card.addView(t, p)
            end
            do
                local t, p = mkIcon("↑", K.ACTIONS.up, C.accent)
                card.addView(t, p)
            end
            do
                local t, p = mkIcon("↓", K.ACTIONS.down, C.accent)
                card.addView(t, p)
            end
            do
                local t, p = mkIcon("✕", K.ACTIONS.del, C.red)
                card.addView(t, p)
            end

            K.ids.flowList.addView(card, LinearLayout.LayoutParams(-1, -2))
            local gap = TextView(activity); gap.setText("")
            K.ids.flowList.addView(gap, LinearLayout.LayoutParams(-1, dp(8)))
        end
    end)
end

--=====================================================================
-- 流程树节点操作回调
--=====================================================================
K.ACTIONS.edit = function(i)
    -- 就地编辑已加入的节点（复用一个简化的编辑弹窗）
    local n = K.FLOW[i]
    if not n then return end
    K.STATE.selected = i
    local typ = n.type
    local host = LinearLayout(activity)
    host.setOrientation(LinearLayout.VERTICAL)
    host.setPadding(dp(16), dp(12), dp(16), dp(8))
    mkLabel(host, "编辑流程块：" .. typ, K.BLOCK_COLOR[typ] or C.ink)
    -- 出错策略：默认沿用已有节点值，各分支用 mkErrorPolicy 覆盖
    local errPolicy = function() return n.onError == "stop" and "stop" or "continue" end
    local function doSave(nn)
        nn.onError = errPolicy()
        K.FLOW[i] = nn
        saveFlow(K.FLOW); K.renderFlow(); K.tip("已更新第 " .. i .. " 步")
    end
    if typ == "下载" or typ == "上传" or typ == "复制文件" then
        local existing = {}
        for _, it in ipairs(n.items or {}) do existing[#existing + 1] = it end
        local et = EditText(activity)
        et.setText(table.concat(existing, "\n")); et.setTextSize(13); et.setGravity(Gravity.TOP)
        styleHint(et)
        host.addView(et, editParams(dp(140)))
        mkPathChips(host, et)
        errPolicy = mkErrorPolicy(host, n.onError == "stop")
        local bSave, bCancel = mkButtons(host, "保存", false)
        local dlg = openDialog(host)
        bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    local items = {}
                    for line in tostring(et.getText()):gmatch("[^\r\n]+") do
                        line = line:match("^%s*(.-)%s*$") or ""
                        if line ~= "" then items[#items + 1] = line end
                    end
                    doSave({ type = typ, items = items })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
    elseif typ == "librime交互" then
        local cbOption = CheckBox(activity)
        cbOption.setText("勾选=option（否则=property）"); cbOption.setChecked(n.kind == "option")
        cbOption.setTextSize(13); host.addView(cbOption, LinearLayout.LayoutParams(-1, -2))
        local cbOn = CheckBox(activity)
        cbOn.setText("option 值 = true"); cbOn.setChecked(n.on == true)
        cbOn.setTextSize(13); host.addView(cbOn, LinearLayout.LayoutParams(-1, -2))
        local eKey = mkField(host, "键名", n.key or "")
        local eVal = mkField(host, "写入值", n.value or "")
        local cbWait = CheckBox(activity)
        cbWait.setText("写入后等待变化（接收 librime 回传）")
        cbWait.setTextSize(13); cbWait.setTextColor(C.accent); cbWait.setChecked(n.mode == "wait")
        host.addView(cbWait, LinearLayout.LayoutParams(-1, -2))
        mkLabel(host, "—— 以下为等待参数（勾选等待才生效）——", C.muted)
        local eWatch = mkField(host, "监视键（留空=同键名）", n.watchKey or "")
        local eExpect = mkField(host, "期望值（留空=任意变化）", n.expect or "")
        local eTimeout = mkField(host, "超时秒数（默认 5）", tostring(n.timeout or 5))
        eTimeout.setInputType(2)
        local cbStop = CheckBox(activity)
        cbStop.setText("超时则停止流程（不勾=超时继续）")
        cbStop.setTextSize(13); cbStop.setChecked(n.timeoutAction == "stop")
        host.addView(cbStop, LinearLayout.LayoutParams(-1, -2))
        errPolicy = mkErrorPolicy(host, n.onError == "stop")
        local bSave, bCancel = mkButtons(host, "保存", false)
        local dlg = openDialog(host)
        bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    doSave({ type = typ, kind = cbOption.isChecked() and "option" or "property",
                             key = tostring(eKey.getText()), value = tostring(eVal.getText()), on = cbOn.isChecked(),
                             mode = cbWait.isChecked() and "wait" or "set",
                             watchKey = tostring(eWatch.getText()),
                             expect = tostring(eExpect.getText()),
                             timeout = tonumber(tostring(eTimeout.getText())) or 5,
                             timeoutAction = cbStop.isChecked() and "stop" or "continue" })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
    elseif typ == "主题应用" then
        local eTheme = mkField(host, "主题名（留空=当前主题）", n.theme or "")
        mkLabel(host, "点选已有主题：", C.accent)
        mkPickList(host, listThemes(), eTheme, "（未扫描到主题，可手动填写）")
        errPolicy = mkErrorPolicy(host, n.onError == "stop")
        local bSave, bCancel = mkButtons(host, "保存", false)
        local dlg = openDialog(host)
        bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    doSave({ type = typ, theme = tostring(eTheme.getText()):match("^%s*(.-)%s*$") or "" })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
    elseif typ == "方案应用" then
        local eSchema = mkField(host, "方案 id（留空=当前方案）", n.schema or "")
        mkSchemaPicker(host, eSchema)
        errPolicy = mkErrorPolicy(host, n.onError == "stop")
        local bSave, bCancel = mkButtons(host, "保存", false)
        local dlg = openDialog(host)
        bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    doSave({ type = typ, schema = tostring(eSchema.getText()):match("^%s*(.-)%s*$") or "" })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
    elseif typ == "函数块" then
        local et = EditText(activity)
        et.setText(tostring(n.code or "")); et.setTextSize(13); et.setGravity(Gravity.TOP)
        styleHint(et)
        host.addView(et, editParams(dp(180)))
        local etDelay = mkField(host, "执行后延时（毫秒），如 500", tostring(n.delay or "0"))
        etDelay.setInputType(2)  -- TYPE_CLASS_NUMBER
        errPolicy = mkErrorPolicy(host, n.onError == "stop")
        local bSave, bCancel = mkButtons(host, "保存", false)
        local dlg = openDialog(host)
        bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function() doSave({ type = typ, code = tostring(et.getText()), delay = tostring(etDelay.getText()) }) end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
    elseif typ == "同步" or typ == "sync" then
        -- r27.169：同步节点新增「最长等待秒数」。
        -- 返回值只说已启动，真正的完成靠轮询引擎维护状态，所以要给一个上限。
        local eTimeout = mkField(host, "最长等待秒数（默认 120）", tostring(n.syncTimeout or 120))
        eTimeout.setInputType(2)
        mkLabel(host, "到点仍在维护不算失败，只标注「同步仍在进行」。", C.muted)
        errPolicy = mkErrorPolicy(host, n.onError == "stop")
        local bSave, bCancel = mkButtons(host, "保存", false)
        local dlg = openDialog(host)
        bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function()
                    local sec = tonumber(tostring(eTimeout.getText())) or 120
                    if sec < 3 then sec = 3 end
                    if sec > 3600 then sec = 3600 end
                    doSave({ type = typ, syncTimeout = sec })
                end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
    else
        -- 部署：无参数，仅可配置出错策略
        errPolicy = mkErrorPolicy(host, n.onError == "stop")
        local bSave, bCancel = mkButtons(host, "保存", false)
        local dlg = openDialog(host)
        bSave.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function()
                pcall(function() doSave({ type = typ }) end)
                pcall(function() dlg.dismiss() end)
            end
        }))
        bCancel.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
            onClick = function() pcall(function() dlg.dismiss() end) end
        }))
    end
end
K.ACTIONS.del = function(i)
    if not K.FLOW[i] then return end
    table.remove(K.FLOW, i)
    if K.STATE.selected > #K.FLOW then K.STATE.selected = #K.FLOW end
    if K.STATE.selected < 1 then K.STATE.selected = 1 end
    saveFlow(K.FLOW); K.renderFlow(); K.tip("已删除第 " .. i .. " 步")
end
K.ACTIONS.up = function(i)
    if i <= 1 or i > #K.FLOW then K.tip("已在顶部") return end
    K.FLOW[i - 1], K.FLOW[i] = K.FLOW[i], K.FLOW[i - 1]
    K.STATE.selected = i - 1
    saveFlow(K.FLOW); K.renderFlow()
end
K.ACTIONS.down = function(i)
    if i < 1 or i >= #K.FLOW then K.tip("已在底部") return end
    K.FLOW[i + 1], K.FLOW[i] = K.FLOW[i], K.FLOW[i + 1]
    K.STATE.selected = i + 1
    saveFlow(K.FLOW); K.renderFlow()
end
K.ACTIONS.runOne = function(i)
    if not K.FLOW[i] then return end
    pcall(runFlow, i)
end

--=====================================================================
-- 顶部按钮绑定
--=====================================================================
K.ids.btnSetting.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
    onClick = function() pcall(function() showSettings() end) end
}))
K.ids.btnReset.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
    onClick = function() pcall(function() showFlowList() end) end
}))
K.ids.btnBack.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
    onClick = function() pcall(function() activity.finish() end) end
}))
K.ids.btnRun.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
    onClick = function() pcall(runFlow) end
}))
K.ids.btnBackFlow.setOnClickListener(luajava.createProxy("android.view.View$OnClickListener", {
    onClick = function() pcall(showFlowPane) end
}))

--=====================================================================
-- 入口：独立工具 Activity
--=====================================================================
function onCreate()
    pcall(function() activity.setTitle("WebDAV同步") end)
    activity.setContentView(K.layout)
    -- 版本自检：每次启动都打印，便于从 logcat 确认设备实际运行的是哪一版
    -- （列目录若报 main.lua:848 setRequestMethod，说明仍是 r27.138 旧版，未替换成功）
    pcall(function() Log.i(K.LOG_TAG, "[WebDAV同步] ===== 启动 版本=" .. K.VERSION .. " 列目录=原始Socket =====") end)
    pcall(renderBlocks)
    pcall(K.renderFlow)
end

function onDestroy()
    -- 无需手动清理；Activity 销毁时 View 随之回收。
end

return nil
