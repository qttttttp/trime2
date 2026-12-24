<!--
SPDX-FileCopyrightText: 2015 - 2024 Rime community
SPDX-FileCopyrightText: 2026 trime2 patch contributors
SPDX-License-Identifier: GPL-3.0-or-later

本仓库全部内容，包括补丁、Lua 工具脚本和内置工具，均按 GPL-3.0-or-later 提供。
上游许可证全文见仓库根目录 LICENSE。
-->

# trime2 补丁版

在上游中文兔输入法（nirenr/trime2）基础上维护的 23 个补丁。

补丁都在 `patches/`，按编号顺序应用；内置工具单独放 `builtin-tools/`，由 16 号补丁接入。GitHub Actions 负责构建和发布。

---

## 功能

### 一、语音输入

上游的语音引擎列表里已有 系统语音、vivo 语音、AI 引擎三项。补丁在此基础上增加以下内容。

**新增：本机识别引擎（SenseVoice int8）**

| 项目 | 说明 |
|---|---|
| 语言 | 中文、英文、日文、韩文、粤语 |
| 识别位置 | 本机；音频不上传，不需要账号或 API Key |
| 联网时机 | 仅首次获取模型，之后飞行模式可用 |

**新增：第二套 AI 配置（ai2）**

上游只有一个 AI 引擎、只能读一套配置。补丁把配置拆为 `asr_config` 与 `asr_config2`，两套可同时启用、在列表中各占一项，因此可同时挂两家服务商按需切换。列表中的名称取各自配置的 `name` 字段，未配置则显示 ai1 / ai2。

**新增：多种 AI 接口形态的支持**

| 能力 | 说明 |
|---|---|
| 接口自动适配 | 专用识别模型（如 `SenseVoiceSmall`、`Qwen3-ASR-1.7B`）走 `/audio/transcriptions` 上传；多模态理解模型（如 `qwen3-omni`）走 `/chat/completions` 音频输入 |
| 接口类型可选 | 可显式指定；留空时按模型名判断 |
| 平台差异兼容 | OpenAI、硅基流动、百炼、智谱等平台的返回格式差异已做兼容 |

使用 AI 引擎需自备 API Key（`asr_config.key` 为必填）。

**新增：静音判停**

静音满 **1.5 秒**自动结束录音。可在语音对话框标题行选择 关闭 / 1.0 / 1.5 / 2.0 / 3.0 秒。该值每次录音重新读取，修改后无需重启输入法。对本地引擎与 AI 引擎生效；vivo 与系统引擎由系统自行判停。

**新增：静音幻觉抑制**

SenseVoice 等模型在纯静音输入上会输出 "Yeah."、"Thank you." 之类的假结果。补丁从输入端拦截：未检测到开口就不送识别。

**新增：录制指示**

键盘上方浮动显示声波与静音倒计时数字，取代原有的开始/结束提示音。

**修补：vivo 引擎在非 vivo 机型上的失败**

上游把「默认」与「vivo」混在同一分支，非 vivo 机型选择系统默认识别时会走进 vivo SDK 并失败。补丁按引擎值分派，「默认」改走系统默认识别服务。

#### 本机引擎对安装包的体积影响

分两部分，只有第一项计入 APK。

| 组成 | 大小 | 是否随 APK |
|---|---|---|
| sherpa-onnx 运行时 | 每 ABI 约 7 MB | **是** |
| SenseVoice 模型包 | 约 150 MB（解压后校验下限 40 MB） | **否**，首次使用时获取 |

运行时部分的实际增量：该 AAR 带 4 个 ABI 和多余的 C/C++ 包装库，总体积 40 MB 以上；补丁在 `jniLibs` 中排除 `libsherpa-onnx-c-api.so`、`libsherpa-onnx-cxx-api.so`、`libonnxruntime4j_jni.so`，并且只保留实际出包的那一个 ABI（通常 arm64-v8a），单 ABI 出包**省约 2~3 MB**。

模型全部存放在应用私有目录，不进 APK，所以包体只增加运行时这一部分。若 AAR 缺失，代码通过反射判空降级，其余语音引擎照常工作，不会编译或运行失败。

**权限：** 只需录音权限（`RECORD_AUDIO`）。模型在应用私有目录，不需要存储权限；本机引擎不需要账号和网络授权。

**手动放置模型**（跳过在线获取，程序会优先导入）：

```
/sdcard/Download/sherpa_models/sensevoice/            # 解压后含 model.onnx、tokens.txt
/sdcard/Download/sherpa_models/<模型文件名>.zip        # 或直接放原始 ZIP
/sdcard/Android/data/com.nirenr.trime/files/sherpa_models/sensevoice/
```

Android 11+ 读取公共 `Download` 目录需要「所有文件访问」权限；放 `Android/data/com.nirenr.trime/...` 则不需要额外授权。

### 二、手写识别

上游用 ML Kit 的 digital-ink 做手写识别。**补丁集成的是引擎本身，模型不随 APK 内置**，第一次使用手写时才获取，因此 APK 体积不因模型变大。识别全程在本机完成，笔迹不上传。

**模型的三种放置方式**，按优先级：

| 方式 | 做法 | 需要联网 |
|---|---|---|
| 应用私有目录 | 模型 zip 放入 `Android/data/com.nirenr.trime/files/offline-models/` | 否 |
| 随包内置 | zip 放进 `app/src/main/assets/mlkit-offline/` 后自行编译，安装器在启动时复制到位 | 否 |
| 联网下载 | 首次使用手写时由手写面板脚本下载 zip 到私有目录 | 是 |

选随包内置时，APK 会相应增大（增量等于模型 zip 体积）。选应用私有目录方式则与联网下载共用同一目标目录，安装器发现文件已在位即直接跳过。

**补丁做了什么：**

- 接入 digital-ink 引擎及其全部传递依赖（tasks、transport、firebase-encoders 等），否则编译期缺符号
- 补全 R8 规则。这些类由 Lua 通过 `luajava.bindClass` 反射调用，R8 静态分析看不到引用，不保留会被整包裁掉，运行时抛 `ClassNotFoundException`；内部实现类还必须原样保留，否则 ML Kit 运行时崩溃
- 新增模型安装器（`MlkitModelInstaller`），把 `assets/mlkit-offline/` 下的模型复制到 ML Kit 读取的固定位置。该目录为空时安装器直接结束并记一条日志，不影响联网下载这条路径

**安装器的作用：** digital-ink 的 AAR 自带 `assets/manifest.json`，其中每个模型包的地址在 AAR 编译期就已固定为 `file:` 形式（指向 `Android/data/<包名>/files/offline-models/<pack>.zip`），运行时改不了。安装器就是把从外部拿到的 zip 放到这个位置，其余校验、解包、写 Mobstore、登记 Icing 全部交给 ML Kit 自己完成，不伪造「已下载」状态。

安装是幂等的：已就绪立即返回；文件齐全且长度一致就跳过，避免重复 IO；版本升级后清理旧残留。整个过程只比对文件长度，不做哈希（zip 的 sha1 由 ML Kit 校验）。

若模型地址是 http：ML Kit 内部有一条 https 校验分支，会让 `http` 地址抛 `INSECURE_URL_ERROR`。此时需通过 `tools/patch-dex-https.py` 在编译后按字节修正，该差异无法用混淆规则复现。

### 三、键盘与主题

**菜单按钮功能替换（23 号）**

长按输入法菜单中任意按钮，可将该按钮的点击行为替换为下列五类功能之一：

| 类别 | 可选内容 |
|---|---|
| 脚本 | 主题 `preset_keys` 中所有 `.lua` 脚本 |
| 打开应用 / 网址 | `command = run` 的项，自动带入当前输入内容 |
| 切换键盘 | `send = Eisu_toggle`，如符号、数字、字母、剪贴板、短语、编辑 |
| 打开设置页 | `send = SETTINGS`，如配色、主题、方案、方案组、键盘 |
| 切换输入状态 | `send = Mode_switch`，如中英、全半角、简繁、单手、悬浮、候选/注释/助记显隐、振动、音效 |

默认主题共 **37 项**可选。列表与所长按的按钮无关，所有按钮显示同一份列表；再次长按，列表首行为「恢复默认点击」。

**临时锁定键盘（29 号）**

上游的 `lock = true` 只用于记录「本方案默认键盘」，表达的是方案的默认值，不是用户这次的选择，因此换输入框、键盘收起重开之后，手动点开的键盘会丢失。补丁按「切换来源」区分两种操作，新增独立的临时锁定状态：

| 操作 | 结果 |
|---|---|
| 手动切换到某个 `lock = true` 的键盘 | 锁定生效，跨输入框、隐藏再显示都保持 |
| 手动切换到 `lock = false` 的键盘 | 解除锁定 |
| 设置为默认键盘 | 解除锁定（避免「锁着一个、默认改成另一个」冲突） |
| 数字/电话/密码/邮箱输入框 | 忽略锁定，强制切换以保证能输入 |

临时锁定状态为静态字段，`setTheme` 重建 InputView 后依然保持。

**主题工作室（10、11、12 号）**

提供主题数据的跨虚拟机只读桥接：

- 主题工作室脚本可直接取得输入法已加载的完整主题数据：样式表、配色、当前键盘布局
- 无需在工具沙箱中重新执行主题 Lua（那样会因缺少真机环境而崩溃）
- 实现方式为把纯数据（数字/字符串/布尔/table）递归序列化为 Lua 字面量，不调用任何 native 引擎方法
- 只读，不初始化：输入法未加载主题时不主动加载。任何「补齐」动作都会真实执行主题脚本、改用户偏好、重建全局表，可能导致正在渲染的键盘样式错乱甚至进程崩溃

配套改动：`ThemeManager` 增加配色表读取；`InputView` 保存当前实际显示键盘的全局快照。

**最近使用工具快捷栏（18 号）**

设置页「切换输入法」状态卡片下方新增工具快捷栏：

- 3 列 × 2 行共 6 个按钮，纯文字无图标，按钮高度固定两行文字
- 标题「常用工具」右侧带三点入口，点击打开工具管理页
- 取值规则：`init.lua` 中 `show=true` 的固定显示；有最近使用时最多显示 5 个并留 1 位；都没有则按目录顺序补足
- 一个工具都没有时整栏隐藏
- 只做纯文本读取与脚本启动，不执行工具内的 Lua 代码

### 四、内置工具

随 APK 打包，首次打开「工具」时自动安装到 `rime/tools/`（通常为 `Documents/rime/tools/`）：

| 工具 | 资源目录 | 安装名称 | 功能 |
|---|---|---|---|
| 主题工作室 | `theme-studio` | 主题工作室 | 改主题配色、样式、键盘布局并实时预览 |
| 一键更新 | `yijian-update` | 一键更新 | 检查并下载安装最新 APK |

- 首次全量写入并生成指纹
- 升级时只覆盖用户未修改过的文件，改过的另存为 `.new`
- 自动发现新增工具目录，加工具无需改补丁和 workflow

工具放在 `builtin-tools/app/src/main/assets/tools/`，根级有 `main.lua` 就算一个工具；`manifest.txt` 写「资源目录|安装名称」的对应关系。安装权限走 `ACTION_MANAGE_UNKNOWN_APP_SOURCES` 引导，安装用 `DownloadManager` 的 `content://` URI，回退 `FileProvider`。

### 五、底层与接口

**JNI 字符串属性通道（09 号）** —— 新增 Java ↔ librime ↔ librime-lua 的字符串键值对数据通道，Lua 侧通过 `context:get_property(key)` / `set_property(key, value)` 读写，与 Java 层共享同一份数据，不经由文件或偏好中转。

**剪贴板变化通知（03 号）** —— 剪贴板内容变化后发送本地广播 `com.trime2.CLIP_CHANGED`，不携带文本内容，避免大文本跨 Binder 拷贝或超限。

---

## 改进与修复

### 性能与稳定性

| 改进 | 说明 |
|---|---|
| 设置页卡顿消除（25） | 打开「默认键盘」设置时，旧实现会执行主题下每个 `keyboards/*.lua`。脚本里「初始化后挂上去」的运行时行为会作用到正在使用的输入法上——打开一次设置页，按键就只剩点击、滑动全部失效；脚本触及 `Key` 还会触发静态初始化崩溃。现改为纯文本解析，不执行脚本 |
| 大文件读写不爆内存（04） | HTTP 下载改为边读边写，不再把整个文件读进内存，内存占用与文件大小无关 |
| 启动崩溃防护（19） | `Key` 静态初始化保持纯 Java 常量初始化。主题脚本在编译期绑定 `Key` 会触发类加载，若其中回调主题加载即形成环，导致启动 FATAL |
| 同步后引擎恢复（27） | 同步完成时先释放 `syncing` 标志再重选方案，否则守卫互相阻塞，表现为「同步完成但引擎没恢复」。判空同时排除空串、纯空白、`.` 开头占位，避免 `selectRimeSchema("")` 清空方案 |
| 同步状态可查询（28） | 新增维护线程状态查询。native 方法缺失（Java 已更新、`.so` 仍是旧版）时返回未知而非「空闲」，避免调用方在同步刚开始时误判完成 |
| 32 位大文件偏移（05） | 修正 `off_t` 兼容性，32 位设备可处理超过 2 GB 的文件 |
| OpenCC 缺字典容错（08） | 新版 OpenCC 用 `JPShinjitai*` 取代 `JPVariants`，缺失时跳过而非中断构建 |

### 显示与交互

| 改进 | 说明 |
|---|---|
| 系统字体优先（02） | 字体集合首项设为占位符时，优先使用系统正在使用的字体；系统字体无法显示的字符按顺序回退到集合后续字体（Android 10+ 支持逐字形回退） |
| SVG 主题可用（22） | 上游新增了 SVG 背景渲染但漏加依赖，导致编译报错 `package com.caverock.androidsvg does not exist`。补全 Android 版 AAR 依赖 |
| 主题更新提示收敛（24） | 内置默认主题的基准随 APK 更新，指纹几乎每次升级都会变化，导致每次启动弹一次提示。现在内置主题与自动生成的补丁不再提示，仅对用户自建主题提示 |
| 默认键盘只读（14） | 读取默认键盘时不再向 `.default` 镜像键回写，避免只读动作污染用户偏好 |

---

## 使用中可能遇到的问题

| 现象 | 原因 | 处理 |
|---|---|---|
| 长按语音提示缺少权限 | 录音权限曾被拒绝，系统不再重复申请 | 在「系统设置 → 应用 → 权限」中手动开启录音 |
| 本地语音模型无法下载 | 无法连接 GitHub Releases | 将模型放置到 `/sdcard/Download/sherpa_models/sensevoice/`（解压后的目录），或 `Android/data/com.nirenr.trime/files/sherpa_models/sensevoice/`，程序会优先导入本地文件 |
| 选择本地引擎后无响应 | 模型尚未就绪 | 等待自动下载完成，或手动放置后重启应用 |
| 手写面板无反应 | 手写模型未就绪 | 联网等待下载完成，或把模型 zip 放进 `Android/data/com.nirenr.trime/files/offline-models/` |
| 编译报缺依赖 | 语音运行时包未下载 | 手动放置至 `app/libs/` 并核对校验值 |
| 自行构建时自检失败 | 补丁、工具、workflow、README 未同步更新 | 四者需一并提交 |

---

## 补丁清单

| 编号 | 文件 | 改动 |
|---|---|---|
| 01 | `01-voice-asr.patch` | 语音/ASR：Manifest、主题 main.lua、AiClient、Speech、VoiceInputDialog、TrimeService；mlkit 调用、异常保护 |
| 02 | `02-font-system-first.patch` | 字体优先取系统字体：`theme/Style.java` |
| 03 | `03-clipboard-broadcast.patch` | 剪贴板变化后发本地广播 `com.trime2.CLIP_CHANGED`（不携带文本） |
| 04 | `04-http-stream.patch` | `androlua/Http.java` 流式读取 |
| 05 | `05-file-offset-compat.patch` | `jni/CMakeLists.txt` 的 `off_t` 兼容 |
| 06 | `06-mlkit-offline.patch` | 手写引擎接入：`build.gradle.kts`、`proguard-rules.pro`、新增 `MlkitModelInstaller.java` |
| 08 | `08-opencc-missing-dict.patch` | `OpenCCDataPlugin.kt` 缺词典时跳过 |
| 09 | `09-runtime-property.patch` | 字符串属性通道：`Rime.java`、`RimeApi.java`、`rime_jni.cc` |
| 10 | `10-ThemeDataBridge-newfile.patch` | 新增 `theme/ThemeDataBridge.java`，只读导出键盘与主题结构 |
| 11 | `11-ThemeManager.patch` | `ThemeManager.getColor()`，供主题工作室读配色表 |
| 12 | `12-InputView.patch` | `InputView` 保存当前键盘 Globals 快照 |
| 14 | `14-KeyboardDefaultFix.patch` | 键盘修复：`Config` 只读偏好、`KeyboardDialog` 不执行键盘脚本、`InputView` 解析失败保持原键盘、`ThemeManager` 按 id 读偏好 |
| 16 | `16-builtin-tools.patch` | 内置工具接入：Manifest 加 `REQUEST_INSTALL_PACKAGES`，`ToolActivity` 调 `ensureInstalled` |
| 18 | `18-RecentToolsBar.patch` | 设置页加常用工具快捷栏 |
| 19 | `19-KeyClinitNoLua.patch` | Key 静态初始化去掉 Lua 依赖，防止启动崩溃 |
| 21 | `21-VoiceFull.patch` | 本地语音：sherpa-onnx 运行时接入、SenseVoice 模型管理、`LocalAsrEngine`、静音判停与录制指示 |
| 22 | `22-androidsvg-dependency.patch` | 补 AndroidSVG 依赖 |
| 23 | `23-MenuButtonLongPress.patch` | 菜单按钮长按，可将点击行为替换为五类功能 |
| 24 | `24-ThemeUpdatedToast.patch` | 主题更新提示收敛 |
| 25 | `25-KeyboardCatalogNoExec.patch` | 键盘目录纯文本解析，不执行脚本 |
| 27 | `27-SyncRestoreSession.patch` | 同步完成恢复引擎会话 |
| 28 | `28-SyncStateQuery.patch` | 同步状态查询 |
| 29 | `29-TempKeyboardLock.patch` | 临时锁定键盘 |

应用顺序：

```
01 → 02 → 03 → 04 → 05 → 06 → 08 → 09 → 10 → 11 → 12
   → 14 → 16 → 18 → 19 → 21 → 22 → 23 → 24 → 25 → 27 → 28 → 29
```

`gradle/wrapper/gradle-wrapper.properties`、`app/data/`、`app/libs/*.aar`、`jni/` 下的子模块源码都不在补丁里，需自行按环境配置。

---

## 构建

`.github/workflows/build-patched.yml` 一条链跑完：拉上游 → 应用 `patches/*.patch` → 复制 `builtin-tools` → 自检 → 签名编译 → 发布 `patched-latest`，同时归档源码快照。`patches/`、`builtin-tools/`、workflow、`README.md` 任一变更都会触发。

构建期还会从 GitHub Releases 取 `sherpa-onnx-2.0.3.aar`（40 MB 以上，含校验，见 21 号补丁的 `app/build.gradle.kts`）。下载失败时可手动放到 `app/libs/sherpa-onnx-2.0.3.aar`，SHA-256 必须为 `4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50`，否则构建会主动报错。

也可直接下载 Releases 中的 `patched-latest` 安装，无需编译。

---

## 复刻要点

- `patches/`、`builtin-tools/`、`.github/workflows/build-patched.yml`、`README.md` 要一起覆盖，少一个自检就可能失败
- 打补丁用 `patch -p1 --fuzz=3 --no-backup-if-mismatch --forward`。不用 `git apply --3way`，浅克隆缺 blob 会直接失败；fuzz 命中会生成 `.orig`，不关备份会被干净检查拦下来。已应用过的补丁靠 `--forward` 跳过
- 06、10 带新文件，重复应用靠 `--forward` 跳过。16 只保留接入改动，工具文件只能放 `builtin-tools/app/src/main/assets/tools/`，塞回补丁会被自检挡掉
- workflow 里每个补丁都有标志物检查。改动补丁名或内容时，把对应标志物一起更新，否则旧标签会误杀构建
- 新加工具只要往 `assets/tools/` 放目录、在 `manifest.txt` 加一行，不用动补丁和 workflow
- `gradle-wrapper.properties` 里的本地路径不进补丁，换台机器自行改回官方地址或本地缓存
- 补丁文件必须保持 LF 换行。用 Windows 编辑器另存为 CRLF 会导致全部 hunk 失配
- 升级前务必删掉仓库里残留的 `13-TrimeService.patch`、`15-SnapshotSync.patch`、`17-KeyClinitGuard.patch`，否则会被 `patches/*.patch` 的 glob 重新扫到（17 号已被 19 号取代）
- 旧编号 13、15、17、20 已不存在。上游大版本更新后，优先检查 01、12、14、18、23，再完整执行一遍，确认无 `.rej` / `.orig` 残留

---

## 许可

本仓库补丁、Lua 脚本与内置工具均按 **GPL-3.0-or-later** 提供，上游许可全文见仓库根目录 `LICENSE`。

语音部分涉及两层授权：

- sherpa-onnx 运行时：Apache-2.0
- SenseVoice 模型权重：FunASR Model Open Source License Agreement v1.1（仓库源码为 MIT，权重单独授权，商用需遵守其署名、模型命名等条款）

模型不随 APK 分发，运行时另行获取。若长期对外分发，建议自建 release 存放模型或改为随包内置，并保留上述版权与许可声明。
