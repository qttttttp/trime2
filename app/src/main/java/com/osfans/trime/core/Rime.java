/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.osfans.trime.core;

import android.annotation.SuppressLint;
import android.text.TextUtils;
import android.util.Log;


import com.androlua.LuaApplication;
import com.osfans.trime.BuildConfig;
import com.osfans.trime.Config;
import com.osfans.trime.R;
import com.osfans.trime.TrimeApplication;
//import com.osfans.trime.core.isStorageAvailable;
import com.osfans.trime.data.opencc.OpenCCDictManager;
import com.osfans.trime.util.Function;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;




public class Rime implements RimeApi, RimeLifecycleOwner {
    public static final int META_SHIFT_ON = RimeKeyEvent.getModifierByName("Shift");
    public static final int META_CTRL_ON = RimeKeyEvent.getModifierByName("Control");
    public static final int META_ALT_ON = RimeKeyEvent.getModifierByName("Alt");
    public static final int META_RELEASE_ON = RimeKeyEvent.getModifierByName("Release");
    private static volatile boolean isAsciiMode;
    private final RimeLifecycleImpl lifecycleImpl = new RimeLifecycleImpl();

    // WARNING: Kotlin Flows cannot be directly mapped to standard Java, this is a conceptual conversion.
    private static final SharedFlowImpl<RimeMessage> messageFlow_ = new SharedFlowImpl<>(15);
    //TODO 获取 LuaApplication.getInstance().getApplicationContext();
    private final TrimeApplication appContext = LuaApplication.getInstance();
    private static volatile boolean isComposing = false;
    private static volatile boolean hasMenu = false;
    private static volatile boolean paging = false;
    private static final RimeOperationController<RimeOperationNotifications> operations = new RimeOperationController<>();
    // Keep in sync with OperationResult in rime_jni.cc.
    private static final int NATIVE_PREPARING = 0, NATIVE_RUNNING = 1, NATIVE_SUCCESS = 2, NATIVE_FAILURE = 3;
    private static final ScheduledExecutorService operationChecks = Executors.newSingleThreadScheduledExecutor(work -> {
        Thread thread = new Thread(work, "rime-operation-check"); thread.setDaemon(true); return thread;
    });

    public static boolean isComposing() {
        return isComposing;
    }

    public static synchronized void toggleOption(String toggle) {
        setRimeOption(toggle, !getRimeOption(toggle));
        Config.updateFeedbackOption(toggle, getRimeOption(toggle));
        if(toggle.equals("ascii_mode"))
           isAsciiMode =getRimeOption(toggle);
    }

    public static boolean isAsciiMode() {
        return isAsciiMode;
    }

    public static boolean isVoidKeycode(int keycode) {
        int XK_VoidSymbol = 0xffffff;
        return keycode <= 0 || keycode == XK_VoidSymbol;
    }

    public boolean onText(CharSequence text) {
        if (text == null || text.length() == 0) return false;
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = simulateRimeKeySequence(text.toString().replace("{}", "{braceleft}{braceright}"));
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    // 对应 Kotlin 的 private set
    private void setComposing(boolean composing) {
        isComposing = composing;
    }

    public static boolean hasMenu() {
        return hasMenu;
    }

    // 对应 Kotlin 的 private set
    private void setHasMenu(boolean hasMenu) {
        this.hasMenu = hasMenu;
    }

    public static boolean isPaging() {
        return paging;
    }

    // 对应 Kotlin 的 private set
    private void setPaging(boolean paging) {
        this.paging = paging;
    }

    @Override
    public SharedFlowImpl<?> getMessage() {
        return messageFlow_;
    }

    @Override
    public RimeLifecycle getLifecycle() {
        return lifecycleImpl;
    }

    @Override
    public Executor getLifecycleExecutor() {
        return RimeLifecycleOwner.super.getLifecycleExecutor();
    }

    @Override
    public RimeLifecycle.State getState() {
        return lifecycleImpl.getCurrentState();
    }

    @Override
    public boolean isReady() {
        return !closing && !reloading && !syncing && lifecycleImpl.getCurrentState() == RimeLifecycle.State.READY;
    }

    @Override
    public RimeSchema getSchemaCached() {
        return schemaCached;
    }

    @Override
    public RimeProto.Status getStatusCached() {
        return statusCached;
    }

    @Override
    public RimeProto.Context.Composition getCompositionCached() {
        return compositionCached;
    }

    @Override
    public RimeProto.Context.Menu getMenuCached() {
        return menuCached;
    }


    private volatile RimeSchema schemaCached;
    private volatile RimeProto.Status statusCached = new RimeProto.Status();
    private volatile RimeProto.Context.Composition compositionCached = new RimeProto.Context.Composition();
    private volatile RimeProto.Context.Menu menuCached = new RimeProto.Context.Menu();

    // Simulating delegated property: AppPrefs.defaultInstance().general.asciiSwitchTips
    private boolean getShowAsciiSwitchTips() {
        // Assume AppPrefs.defaultInstance().general.getAsciiSwitchTips() is implemented in Java
        //return AppPrefs.defaultInstance().general.getAsciiSwitchTips();
        return false;
    }

    private String lastAsciiTipsText = "";
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private AtomicReference<ScheduledFuture<?>> asciiSwitchTipsJob = new AtomicReference<>(null);

    private final RimeDispatcher dispatcher;
    private final Object lifecycleLock = new Object();
    private volatile boolean closing;
    private volatile boolean reloading;
    private volatile boolean syncing;
    public boolean isSyncingUserData(){return syncing;}
    // 仅由 rime-main 读写，记录是否需要执行 Native 销毁。
    private boolean nativeStarted;

    public Rime(Runnable runnable) {
        RimeOperationNotifications.clearStaleNotifications(appContext);
        this.dispatcher = new RimeDispatcher(new RimeDispatcher.RimeController() {
            @Override
            public void nativeStartup() {
                // 兼容仍直接调用静态 JNI 接口的 Java/Lua 代码：启动、恢复方案、
                // 首次 session/status 查询作为一个整体，与这些接口互斥。
                synchronized (Rime.class) {
                    if (closing) return;
                    Log.w("rime", "nativeStartup: ");
                    startRime(false, Rime.this, null);
                    nativeStarted = true;
                    if (closing) return;
                    runnable.run();
                    RimeProto.Status status = readCurrentStatus();
                    cacheInitialStatus(status);
                    synchronized (lifecycleLock) {
                        if (closing) return;
                        lifecycleImpl.emitState(RimeLifecycle.State.READY);
                    }
                    publishCurrentStatus(status);
                }
            }

            @Override
            public void nativeFinalize() {
                try {
                    synchronized (Rime.class) {
                        if (nativeStarted) {
                            Log.w("rime", "nativeFinalize: ");
                            exitRime();
                            nativeStarted = false;
                        }
                    }
                } finally {
                    operations.stop(Rime.this, "引擎已关闭，任务跟踪已中断");
                    synchronized (lifecycleLock) {
                        closing = true;
                        if (lifecycleImpl.getCurrentState() != RimeLifecycle.State.STOPPING)
                            lifecycleImpl.emitState(RimeLifecycle.State.STOPPING);
                        lifecycleImpl.emitState(RimeLifecycle.State.STOPPED);
                    }
                    unregisterRimeMessageHandler(mMessageHandler);
                    scheduler.shutdownNow();
                }
            }
        });
    }

    private <T> T withRimeContext(Callable<T> block) {
        if (!isReady()) return null;
        // JNI 回调若来自其他线程，不能持有 Rime 锁再等待 rime-main。
        if (Thread.holdsLock(Rime.class) && !dispatcher.isWorkerThread()) {
            Log.w("rime", "Skip synchronous dispatcher call from JNI callback");
            return null;
        }
        return dispatcher.submit(() -> {
            synchronized (Rime.class) {
                if (!isReady()) return null;
                return block.call();
            }
        });
    }

    // --- RimeApi Implementation (Public Methods) ---

    @Override
    public boolean isEmpty() {
        return Boolean.TRUE.equals(withRimeContext(new Callable<Boolean>() {
            @Override
            public Boolean call() throws Exception {
                return getCurrentRimeSchema().equals(".default");
            }
        })); // 無方案
    }

    @Override
    public void deploy() {
        requestDeploy();
    }

    /** 返回是否成功进入工作队列，供部署对话框处理引擎未就绪的情况。 */
    public boolean requestDeploy() {
        return reload(true);
    }

    public boolean requestDeploy(java.util.function.Consumer<RimeOperationNotifications> started) {
        return reload(true, started);
    }

    public RimeOperationNotifications currentOperation() {
        RimeOperationController.Operation<RimeOperationNotifications> operation = operations.current();
        RimeOperationNotifications current = operation == null ? null : operation.task;
        return current != null && current.isActive() ? current : null;
    }

    public void restart() {
        reload(false);
    }

    private boolean reload(boolean fullCheck) {
        return reload(fullCheck, null);
    }

    private boolean reload(boolean fullCheck, java.util.function.Consumer<RimeOperationNotifications> started) {
        synchronized (lifecycleLock) {
            if (!isReady() || (fullCheck && operations.current() != null)) return false;
            reloading = true;
            // 部署和重启本来就是耗时操作，明确异步执行，不再靠 submit 超时返回。
            boolean accepted = dispatcher.tryDispatch(() -> {
                synchronized (Rime.class) {
                    if (closing) return;
                    RimeProto.Status status;
                    try {
                        if (closing) return;
                        // Join and finish the previous operation before assigning a new callback owner.
                        exitRime();
                        nativeStarted = false;
                        startRime(fullCheck, this, started);
                        nativeStarted = true;
                        status = readCurrentStatus();
                        cacheInitialStatus(status);
                    } catch (RuntimeException | LinkageError e) {
                        operations.stop(this, "部署无法完成：" + e);
                        throw e;
                    } finally {
                        reloading = false;
                    }
                    publishCurrentStatus(status);
                }
            });
            if (!accepted) reloading = false;
            return accepted;
        }
    }

    @Override
    public boolean syncUserData() {
        return requestUserDataSync(null);
    }

    /** UI callers enqueue synchronization without blocking the main thread or racing restart/deploy. */
    public boolean requestUserDataSync(java.util.function.Consumer<UserDataSync.Result> done){
        return requestUserDataSync(done, null);
    }

    public boolean requestUserDataSync(java.util.function.Consumer<UserDataSync.Result> done,
            java.util.function.Consumer<RimeOperationNotifications> started){
        synchronized(lifecycleLock){
            if(!isReady()||isComposing()||operations.current()!=null)return false;
            final String syncGroup=Config.getGroup();syncing=true;
            boolean accepted=dispatcher.tryDispatch(()->{
                if (closing) { syncing = false; return; }
                RimeOperationNotifications notifications=RimeOperationNotifications.synchronization(appContext,syncGroup);
                RimeOperationController.Operation<RimeOperationNotifications> operation = operations.begin(this, true, notifications);
                UserDataSync.Result result = new UserDataSync.Result(false, "", "同步任务意外中断");
                try{
                    notifications.started();
                    if(started!=null)started.accept(notifications);
                    result=UserDataSync.execute(new UserDataSync.Backend(){
                    Rime.Consumer<RimeMessage<?>> listener;
                    String schema;boolean ascii;
                    public void listen(java.util.function.Consumer<Boolean> terminal){listener=event->{if(event instanceof RimeMessage.DeployMessage){RimeMessage.DeployMessage.State state=((RimeMessage.DeployMessage)event).getData();if(state!=RimeMessage.DeployMessage.State.Start)terminal.accept(state==RimeMessage.DeployMessage.State.Success);}};registerRimeMessageHandler(listener);}
                    public void unlisten(){if(listener!=null)unregisterRimeMessageHandler(listener);}
                    public boolean start(){synchronized(Rime.class){if(closing||!operations.matches(operation.id))return false;notifications.stage("保存当前输入会话，准备同步");schema=getCurrentRimeSchema();ascii=getRimeOption("ascii_mode");return syncRimeUserDataForOperation(operation.id);}}
                    // No Rime.class lock while joining: native notifications arrive on another thread.
                    public void await(){joinRimeMaintenance();}
                    public Boolean result(){synchronized(Rime.class){int state=getRimeMaintenanceState(operation.id);return state==NATIVE_SUCCESS?Boolean.TRUE:state==NATIVE_FAILURE?Boolean.FALSE:null;}}
                    public String directory(){return getRimeSyncDirectory();}
                    public void restore(){synchronized(Rime.class){if(!closing){
                        // 必须先放开 syncing：selectRimeSchema 走 withRimeContext、publishCurrentStatus
                        // 里也有 isReady() 守卫，而 isReady() 带 !syncing —— 不放掉就是自己挡自己，
                        // 方案不重选、状态不发布，表现成「同步完成但引擎没恢复」。
                        syncing=false;
                        notifications.stage("恢复输入方案与输入会话");
                        // 判空要严谨：空串 / 纯空白 / 以 . 开头（.default 之类占位）都不选。
                        // 原来只判 !startsWith(".")，空串能通过 —— selectRimeSchema("") 等于
                        // 主动把当前方案清空，表现成「同步后输入方案偏好丢了」。
                        if(schema!=null){String s=schema.trim();if(!s.isEmpty()&&!s.startsWith("."))selectRimeSchema(s);}
                        setRimeOption("ascii_mode",ascii);
                        RimeProto.Status status=readCurrentStatus();
                        cacheInitialStatus(status);
                        publishCurrentStatus(status);
                        emitResponse();
                    }}}
                });}catch(RuntimeException | LinkageError e){Log.e("UserDataSync","Dictionary sync failed",e);result=new UserDataSync.Result(false,"","用户词库同步失败："+e);}finally{
                    syncing=false;
                    operations.finish(operation.id,result.success,result.message+(result.directory.isEmpty()?"":"\n本机同步目录："+result.directory));
                }
                if(!closing&&!syncGroup.equals(Config.getGroup()))restart();
                if(done!=null)done.accept(result);
            });
            if(!accepted)syncing=false;return accepted;
        }
    }

    @Override
    public boolean processKey(int value, long modifiers, boolean isVirtual) {
        return Boolean.TRUE.equals(withRimeContext(() -> Rime.this.processKeyInner(value, (int) modifiers, isVirtual)));
    }

    @Override
    public boolean processKey(int value) {
        return RimeApi.super.processKey(value);
    }

    @Override
    public boolean processKey(int value, long modifiers) {
        return RimeApi.super.processKey(value, modifiers);
    }

    @Override
    public boolean processKey(KeyValue value, KeyModifiers modifiers) {
        return RimeApi.super.processKey(value, modifiers);
    }

    @Override
    public boolean processKey(KeyValue value, KeyModifiers modifiers, boolean isVirtual) {
        return Boolean.TRUE.equals(withRimeContext(() -> processKeyInner(value.getValue(), modifiers.toInt(), isVirtual)));
    }

    @Override
    public boolean simulateKeySequence(String sequence) {
        boolean composing = isComposing();
        if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:old1 "+composing);
        return Boolean.TRUE.equals(withRimeContext(() -> {
            //Timber.d("simulateKeySequence: " + sequence);
            String old = compositionCached.getCommitTextPreview();
            if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:old2 "+old );
            boolean success = simulateRimeKeySequence(sequence);
            if (success) {
                RimeProto.Commit commit = getRimeCommit();
                String input = getRimeRawInput();
                if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:1 "+commit);
                if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:2 "+input );
                if (commit.getText() != null && !commit.getText().isEmpty()) {
                    emitResponse(commit);
                    if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:3 "+isComposing() );
                    if(composing&&!isComposing()&&commit.getText().equals(old))
                        emitResponse(new RimeProto.Commit(sequence));
                    return true;
                } else if(!input.isEmpty()){
                   if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:4 "+input);
                    emitResponse(commit);
                    return true;
                } else {
                    //if(!TextUtils.isEmpty(old)) {
                    //    emitResponse(new RimeProto.Commit(old));
                    //    clearRimeComposition();
                    //}
                    if(BuildConfig.DEBUG)Log.w("rime", "simulateKeySequence:5 "+sequence);
                    emitResponse(new RimeProto.Commit(sequence));
                    return false;
                }
            } else {
                return false;
            }
        }));//.also(result -> //Timber.d("simulateKeySequence " + (result ? "success" : "failed")));
    }

    @Override
    public boolean selectCandidate(int idx) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = selectRimeCandidate(idx);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public boolean forgetCandidate(int idx) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = forgetRimeCandidate(idx);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public boolean selectPagedCandidate(int idx) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = selectRimeCandidateOnCurrentPage(idx);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public boolean deletedPagedCandidate(int idx) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = deleteRimeCandidateOnCurrentPage(idx);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public boolean changeCandidatePage(boolean backward) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = changeRimeCandidatePage(backward);
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public void moveCursorPos(int position) {
         withRimeContext((Callable<String>) () -> {
             setRimeCaretPos(position);
             Rime.this.emitResponse();
             return null;
         });
    }

    @Override
    public SchemaItem[] availableSchemata() {
        return withRimeContext(Rime::getAvailableRimeSchemaList);
    }

    @Override
    public SchemaItem[] enabledSchemata() {
        return withRimeContext(Rime::getSelectedRimeSchemaList);
    }

    @Override
    public boolean setEnabledSchemata(String[] schemaIds) {
        return Boolean.TRUE.equals(withRimeContext(() -> selectRimeSchemas(schemaIds)));
    }

    @Override
    public SchemaItem[] selectedSchemata() {
        return withRimeContext(Rime::getRimeSchemaList);
    }

    @Override
    public String selectedSchemaId() {
        return withRimeContext(Rime::getCurrentRimeSchema);
    }

    @Override
    public boolean selectSchema(String schemaId) {
        return Boolean.TRUE.equals(withRimeContext(() -> selectRimeSchema(schemaId)));
    }

    @Override
    public RimeSchema currentSchema() {
        return withRimeContext(() -> new RimeSchema(getCurrentRimeSchema()));
    }

    public MenuSnapshot menuSnapshot() {
        return menuSnapshot(java.util.Collections.emptySet());
    }
    public MenuSnapshot menuSnapshot(java.util.Set<String> requested) {
        final java.util.Set<String> names=new java.util.LinkedHashSet<>(requested);
        return withRimeContext(() -> {
            String id=getCurrentRimeSchema();
            RimeSchema schema=schemaCached;
            if(schema==null||!id.equals(schema.getSchemaId()))schema=new RimeSchema(id);
            return new MenuSnapshot(id,getRimeSchemaList(),schema.getSwitches(),names,Rime::getRimeOption);
        });
    }

    public boolean toggleMenuSwitch(String schemaId,int index) {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            if(!schemaId.equals(getCurrentRimeSchema()))return false;
            RimeSchema schema=schemaCached;
            if(schema==null||!schemaId.equals(schema.getSchemaId()))schema=new RimeSchema(schemaId);
            java.util.List<RimeSchema.Switch> switches=schema.getSwitches();
            if(index<0||index>=switches.size()||!MenuSwitches.visible(switches.get(index)))return false;
            MenuSwitches.toggle(switches.get(index),Rime::getRimeOption,Rime::setRimeOption);
            emitResponse();return true;
        }));
    }

    @Override
    public boolean commitComposition() {
        return Boolean.TRUE.equals(withRimeContext(() -> {
            boolean it = commitRimeComposition();
            if (it) Rime.this.emitResponse();
            return it;
        }));
    }

    @Override
    public void clearComposition() {
        withRimeContext((Callable<String>) () -> {
            clearRimeComposition();
            Rime.this.emitResponse();
            return null;
        });
    }

    @Override
    public void setRuntimeOption(String option, boolean value) {
        withRimeContext((Callable<String>) () -> {
            setRimeOption(option, value);
            Config.updateFeedbackOption(option, getRimeOption(option));
            return null;
        });
    }

    public void toggleRuntimeOption(String option) {
        withRimeContext((Callable<String>) () -> {
            toggleOption(option);
            return null;
        });
    }

    @Override
    public boolean getRuntimeOption(String option) {
        return Boolean.TRUE.equals(withRimeContext(() -> getRimeOption(option)));
    }

    @Override
    public void setProperty(String prop, String value) {
        withRimeContext((Callable<String>) () -> {
            setRimeProperty(prop, value);
            return null;
        });
    }

    @Override
    public String getProperty(String prop) {
        return withRimeContext(() -> getRimeProperty(prop));
    }

    @Override
    public CandidateItem[] getCandidates(int startIndex, int limit) {
        return withRimeContext(() -> getRimeCandidates(startIndex, limit));
    }

    // --- Private Helper Methods ---

    @SuppressLint("StringFormatIn//Timber")
    public static synchronized void startRime(boolean fullCheck) {
        startRime(fullCheck, null, null);
    }

    private static void startRime(boolean fullCheck, Rime owner,
            java.util.function.Consumer<RimeOperationNotifications> started) {
        RimeOperationController.Operation<RimeOperationNotifications> operation = beginDeployment(owner, fullCheck);
        try {
            if (started != null && operation.task != null) started.accept(operation.task);
            DataManager.sync();
            launchRime(DataManager.getSharedDataDir().getAbsolutePath(),
                    DataManager.getUserDataDir().getAbsolutePath(), BuildConfig.BUILD_VERSION_NAME,
                    fullCheck, operation);
        } catch (RuntimeException | LinkageError e) {
            operations.finish(operation.id, false, "部署无法完成：" + e);
            throw e;
        }
    }

    private static RimeOperationController.Operation<RimeOperationNotifications> beginDeployment(
            Rime owner, boolean fullCheck) {
        RimeOperationNotifications task = fullCheck
                ? RimeOperationNotifications.deployment(LuaApplication.getInstance(), Config.getGroup()) : null;
        RimeOperationController.Operation<RimeOperationNotifications> operation = operations.begin(owner, false, task);
        if (task != null) {
            task.started();
            task.stage("准备部署引擎");
        }
        return operation;
    }

    private static void launchRime(String sharedDir, String userDir, String version, boolean fullCheck,
            RimeOperationController.Operation<RimeOperationNotifications> operation) {
        try {
            Config.resetFeedbackState();
            boolean started = startupRimeForOperation(sharedDir, userDir, version, fullCheck, operation.id);
            if (!started) {
                // A normal startup may need no maintenance. An explicit full deployment must start.
                operations.finish(operation.id, !fullCheck && operation.task == null,
                        fullCheck ? "部署未启动，无法完成引擎初始化，请检查执行记录" : "引擎未启动维护任务");
            } else {
                scheduleOperationCheck(operation);
            }
        } catch (RuntimeException | LinkageError e) {
            operations.finish(operation.id, false, "引擎初始化失败：" + e);
            throw e;
        }
    }

    /** A single queued check per operation; long native work never causes an assumed success. */
    private static void scheduleOperationCheck(RimeOperationController.Operation<RimeOperationNotifications> operation) {
        if (!operations.matches(operation.id)) return;
        operationChecks.schedule(() -> {
            if (!operations.matches(operation.id)) return;
            Runnable check = () -> {
                try {
                    synchronized (Rime.class) {
                        if (!operations.matches(operation.id)) return;
                        int state = getRimeMaintenanceState(operation.id);
                        if (state == NATIVE_SUCCESS || state == NATIVE_FAILURE) operations.nativeFinished(operation.id, state == NATIVE_SUCCESS);
                        else if (state != NATIVE_PREPARING && state != NATIVE_RUNNING) {
                            operations.finish(operation.id, false,
                                    "部署状态异常：引擎维护已停止或被替换，未收到完整的结束回调");
                        }
                    }
                } catch (RuntimeException | LinkageError e) {
                    operations.finish(operation.id, false, "无法确认引擎任务状态：" + e);
                }
                scheduleOperationCheck(operation);
            };
            if (operation.owner instanceof Rime) {
                Rime owner = (Rime) operation.owner;
                if (!owner.dispatcher.tryDispatch(check)) {
                    operations.finish(operation.id, false, "引擎工作队列已关闭，任务跟踪已中断");
                }
            } else check.run();
        }, 5, TimeUnit.SECONDS);
    }

    private boolean processKeyInner(int value, int modifiers, boolean isVirtual) {
        //lastAsciiTipsText = getAsciiTipsText();
        boolean handled = processRimeKey(value, modifiers);
        emitResponse();
        if (!handled) {
            handleRimeMessage(
                    9, // RimeMessage.MessageType.Key,
                    new Object[]{value, modifiers, isVirtual}
            );
        }
        return handled;
    }

    private String getAsciiTipsText() {
        RimeProto.Status status = getRimeStatus();
        if (status.isAsciiMode()) {
            return "En";
        } else if (status.getSchemaName() != null &&
                !status.getSchemaName().startsWith(".")) {
            // Java equivalent of take(2)
            return status.getSchemaName();
            //return status.getSchemaName().length() >= 2 ? status.getSchemaName().substring(0, 2) : status.getSchemaName();
        } else {
            return "";
        }
    }

    public void emitResponse() {
        emitResponse(Rime.getRimeCommit());
    }

    private void emitResponse(RimeProto.Commit commit) {
        handleRimeMessage(4, new Object[]{commit});

        RimeProto.Context context = getRimeContext();
        handleRimeMessage(5, new Object[]{context.getComposition()});

        //if (context.getComposition().getLength() <= 0 && !lastAsciiTipsText.equals(getAsciiTipsText())) {
        //    showAsciiSwitchTips();
        //}

        if (getRimeOption("paging_mode")) {
            handleRimeMessage(6, new Object[]{context.getMenu()});
        } else {
            CandidateItem[] candidates = getRimeCandidates(0, 1);
            handleRimeMessage(
                    8,
                    new Object[]{candidates.length, candidates}
            );
        }
        handleRimeMessage(7, new Object[]{getRimeStatus()});
    }

    public static void handleRimeMessage(int type, Object[] params) {
        // JNI forwards task stages and native errors; preserve severity for unrecognized errors.
        if (type == 10) {
            long id = callbackOperationId(params, 2);
            RimeOperationNotifications current = operations.task(id);
            boolean error = params != null && params.length > 1 && "error".equals(params[1]);
            // Automatic startup normally stays silent, but initialization errors need a result too.
            if (current == null && error) current = ensureOperationTask(id);
            if (current != null && params.length > 0) {
                String source = params.length > 3 ? String.valueOf(params[3]) : (error ? "E" : "I");
                boolean progress = params.length <= 4 || !"raw".equals(params[4]);
                current.onEngineLog(String.valueOf(params[0]), error, source, progress);
            }
            return;
        }
        // 1. 调用静态工厂方法创建消息
        RimeMessage<?> message = RimeMessage.nativeCreate(type, params);

        if (message instanceof RimeMessage.DeployMessage) {
            long id = callbackOperationId(params, 1);
            if (!operations.matches(id)) return;
            RimeMessage.DeployMessage.State state = ((RimeMessage.DeployMessage) message).getData();
            // Process the operation before UI listeners, including while the service is closing.
            if (state == RimeMessage.DeployMessage.State.Start) {
                RimeOperationNotifications task = ensureOperationTask(id);
                RimeOperationController.Operation<RimeOperationNotifications> operation = operations.current();
                if (task != null && operation != null && operation.id == id && !operation.synchronization) {
                    task.stage("生成 OpenCC 转换词典");
                    OpenCCDictManager.buildOpenCCDict();
                }
            } else {
                operations.nativeFinished(id, state == RimeMessage.DeployMessage.State.Success);
            }
        }

        // 2. 日志记录 (//Timber 在 Java 中推荐使用占位符或字符串拼接)
        //Timber.d("Handling %s", message);

        // 3. 遍历并执行所有处理器
        // 假设 rimeMessageHandlers 是一个 List<Consumer<RimeMessage<?>>>
        // 或者类似的函数式接口集合
        for (Consumer<RimeMessage<?>> handler : rimeMessageHandlers) {
            try { handler.accept(message); }
            catch (RuntimeException e) { Log.e("rime", "Rime message listener failed", e); }
        }

        // 4. 发送到 Flow (MutableSharedFlow 的 tryEmit 在 Java 中可以直接调用)
        messageFlow_.tryEmit(message);
    }

    private static long callbackOperationId(Object[] params, int index) {
        if (params == null || params.length <= index) return 0;
        try { return Long.parseLong(String.valueOf(params[index])); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static RimeOperationNotifications ensureOperationTask(long id) {
        return operations.attach(id, () -> {
            RimeOperationController.Operation<RimeOperationNotifications> operation = operations.current();
            RimeOperationNotifications task = operation.synchronization
                    ? RimeOperationNotifications.synchronization(LuaApplication.getInstance(), Config.getGroup())
                    : RimeOperationNotifications.deployment(LuaApplication.getInstance(), Config.getGroup());
            task.started();
            return task;
        });
    }

    public void handleRimeMessage(RimeMessage<?> message) {
        if (message instanceof RimeMessage.SchemaMessage) {
            RimeProto.Status status = getRimeStatus();
            if (status != null) cacheInitialStatus(status);
        } else if (message instanceof RimeMessage.OptionMessage) {
            RimeMessage.OptionMessage msg = (RimeMessage.OptionMessage) message;
            RimeProto.Status status = getRimeStatus();
            if (status == null) return;
            isComposing=status.isComposing();
            this.statusCached = status;
            updateSchemaCached(status);

            if ("ascii_mode".equals(msg.getData().getOption())) {
                isAsciiMode =status.isAsciiMode();
                showAsciiSwitchTips();
            }

        } else if (message instanceof RimeMessage.DeployMessage) {
            // The static native entry point already handled the matching operation exactly once.

        } else if (message instanceof RimeMessage.CompositionMessage) {
            RimeProto.Context.Composition data = ((RimeMessage.CompositionMessage) message).getData();
            isComposing=statusCached.isComposing();
            this.compositionCached = data;
         } else if (message instanceof RimeMessage.CandidateMenuMessage) {
            RimeProto.Context.Menu menu = ((RimeMessage.CandidateMenuMessage) message).getData();
            paging = menu.getPageNumber() != 0;
            hasMenu = menu.getCandidates() != null && menu.getCandidates().length!=0;

        } else if (message instanceof RimeMessage.CandidateListMessage) {
            RimeMessage.CandidateListMessage.Data list = ((RimeMessage.CandidateListMessage) message).getData();
            hasMenu = list.getCandidates() != null && list.getCandidates().length!=0;

        } else if (message instanceof RimeMessage.StatusMessage) {
            RimeProto.Status status = ((RimeMessage.StatusMessage) message).getData();
            if (status != null) cacheInitialStatus(status);
        }
    }

    private void updateSchemaCached(RimeProto.Status status) {
        try {
            String schemaId = status.getSchemaId();
            String schemaName = status.getSchemaName();
            // Engine response update won't send SchemaMessage, but usually update RimeStatus
            if (schemaCached==null||!schemaId.equals(schemaCached.getSchemaId())) {
                schemaCached = new RimeSchema(schemaId);
                // notify downstream consumers that schema has changed
                RimeMessage.SchemaMessage message = new RimeMessage.SchemaMessage(
                        new SchemaItem(schemaId, schemaName)
                );
                messageFlow_.tryEmit(message);
            }
        }catch (Exception e){
            e.printStackTrace();
        }

    }

    private void showAsciiSwitchTips() {
        //Function.printStackTrace("showAsciiSwitchTips");
        if (!getShowAsciiSwitchTips()) return;
        String tipsText = getAsciiTipsText();
        if (tipsText.isEmpty()) return;

        RimeProto.Context.Composition tips = new RimeProto.Context.Composition(tipsText);
        handleRimeMessage(5, new Object[]{tips});

        // Cancel previous job if running
        ScheduledFuture<?> prevJob = asciiSwitchTipsJob.getAndSet(null);
        if (prevJob != null) {
            prevJob.cancel(true);
        }

        // Schedule the new job (1000L delay)
        Runnable job = () -> {
            RimeProto.Context ctx = getRimeContext();
            handleRimeMessage(5, new Object[]{ctx.getComposition()});
        };
        asciiSwitchTipsJob.set(scheduler.schedule(job, 1000L, TimeUnit.MILLISECONDS));
    }
    // Schema/Option 可能在 Native 创建 session 的过程中回调。缓存查询延后到
    // 当前 JNI 操作返回之后；不能在回调内再次触发 session 创建。
    private final Rime.Consumer<RimeMessage<?>> mMessageHandler = this::onRimeMessage;

    private void onRimeMessage(RimeMessage<?> message) {
        if (closing) return;
        // Native synchronization uses deploy notifications internally; its UI reports sync results.
        if(syncing&&message instanceof RimeMessage.DeployMessage)return;
        if (message instanceof RimeMessage.SchemaMessage || message instanceof RimeMessage.OptionMessage) {
            if (isReady()) dispatcher.tryDispatch(() -> {
                synchronized (Rime.class) {
                    if (isReady()) handleRimeMessage(message);
                }
            });
        } else {
            handleRimeMessage(message);
            // 若部署完成通知晚于 startupRime 返回，也在工作队列重新读取状态。
            if (message instanceof RimeMessage.DeployMessage
                    && ((RimeMessage.DeployMessage) message).getData() == RimeMessage.DeployMessage.State.Success
                    && isReady()) {
                dispatcher.tryDispatch(() -> {
                    synchronized (Rime.class) {
                        if (isReady()) publishCurrentStatus(readCurrentStatus());
                    }
                });
            }
        }
    }

    public void startup() {
        synchronized (lifecycleLock) {
            if (closing || lifecycleImpl.getCurrentState() != RimeLifecycle.State.STOPPED) return;
            if (appContext.isStorageAvailable()) {
                registerRimeMessageHandler(mMessageHandler);
                lifecycleImpl.emitState(RimeLifecycle.State.STARTING);
                dispatcher.start();
            }
        }
    }

    public void finalize() {
        synchronized (lifecycleLock) {
            if (lifecycleImpl.getCurrentState() == RimeLifecycle.State.STOPPED) return;
            if (!closing) {
                closing = true;
                lifecycleImpl.emitState(RimeLifecycle.State.STOPPING);
            }
        }
        operations.stop(this, "输入法正在关闭，任务跟踪已中断");
        unregisterRimeMessageHandler(mMessageHandler);
        scheduler.shutdownNow();
        // 不能持有生命周期锁等待工作线程；STARTING 状态也必须完成清理。
        dispatcher.stop();
    }


    // --- Companion Object / Static JNI Methods ---

    static {
        System.loadLibrary("rime_jni");
    }

    // Read-only library metadata; available before the engine starts.
    public static native String getLibrimeVersion();
    public static native String getLuaVersion();
    public static native String getOpenCCVersion();

    // Callbacks may register/unregister on the UI thread while native Rime emits messages.
    private static final CopyOnWriteArrayList<Consumer<RimeMessage<?>>> rimeMessageHandlers = new CopyOnWriteArrayList<>();

    private static RimeProto.Status readCurrentStatus() {
        try {
            return getRimeStatus();
        } catch (RuntimeException e) {
            Log.w("rime", "Unable to read initial schema status", e);
            return null;
        }
    }

    private void cacheInitialStatus(RimeProto.Status status) {
        if (status == null) return;
        statusCached = status;
        isComposing = status.isComposing();
        isAsciiMode = status.isAsciiMode();
        updateSchemaCached(status);
    }

    private void publishCurrentStatus(RimeProto.Status status) {
        if (!isReady() || status == null || TextUtils.isEmpty(status.getSchemaId())) return;
        // 使用 READY 前已取得的状态，不再从另一个线程触发首次 session 创建。
        handleRimeMessage(7, new Object[]{status});
        String name = TextUtils.isEmpty(status.getSchemaName()) ? status.getSchemaId() : status.getSchemaName();
        handleRimeMessage(1, new Object[]{status.getSchemaId() + "/" + name});
    }

    // Preserve the public Java/Lua API; native work also receives its immutable task id.
    // init
    public static synchronized void startupRime(
            String sharedDir,
            String userDir,
            String versionName,
            boolean fullCheck
    ) {
        launchRime(sharedDir, userDir, versionName, fullCheck, beginDeployment(null, fullCheck));
    }

    private static native boolean startupRimeForOperation(String sharedDir, String userDir,
            String versionName, boolean fullCheck, long operationId);

    public static synchronized void exitRime() {
        RimeOperationController.Operation<RimeOperationNotifications> operation = operations.current();
        try { exitRimeForOperation(); }
        finally {
            if (operation != null) operations.finish(operation.id, false, "引擎已关闭，任务跟踪已中断");
        }
    }

    private static native void exitRimeForOperation();

    public static synchronized native boolean deployRimeSchemaFile(String schemaFile);

    public static synchronized native boolean deployRimeConfigFile(
            String fileName,
            String versionKey
    );

    public static synchronized boolean syncRimeUserData() {
        if (operations.current() != null) return false;
        RimeOperationNotifications task = RimeOperationNotifications.synchronization(
                LuaApplication.getInstance(), Config.getGroup());
        RimeOperationController.Operation<RimeOperationNotifications> operation = operations.begin(null, true, task);
        task.started();
        try {
            // 必须在启动同步之前采集！
            // native 的 sync() 第一件事就是 session_.reset()（rime_jni.cc），随后
            // synchronizing_ 为真、session() 恒返回 0。此时再 getCurrentRimeSchema()
            // 只能拿到空串，而下面的判断是 !schema.startsWith(".") —— 空串能通过，
            // 于是 selectRimeSchema("") 把当前方案清掉，表现成「同步后输入方案偏好丢了」。
            // ascii_mode 同理会被读成 false。
            // 实例路径（requestUserDataSync 的 Backend.start()）就是在同步前采集的，
            // 这里对齐它的时序。
            final String schema = getCurrentRimeSchema();
            final boolean ascii = getRimeOption("ascii_mode");
            boolean started = syncRimeUserDataForOperation(operation.id);
            if (started) {
                scheduleOperationCheck(operation);
                // 静态路径没有实例的 Backend.restore()，也从来没人调 joinRimeMaintenance。
                // native 里的 synchronizing_ 一旦为真，session() 就恒返回 0（见 rime_jni.cc 的 session()），
                // 引擎此后拿不到任何会话——同步一次，输入法就永久失效。
                // 这里补一个收尾线程：等维护线程退出、放开 synchronizing_，恢复会话与状态。
                //
                // 注意：本方法是 static，不能碰实例成员。closing / cacheInitialStatus /
                // publishCurrentStatus / emitResponse 全都是实例的，直接调会编译失败
                // （javac: non-static variable/method cannot be referenced from a static context）。
                // 恢复所需的动作其实都能静态完成：
                //   joinRimeMaintenance / selectRimeSchema / setRimeOption / readCurrentStatus 都是 static；
                //   状态与提交通过静态 handleRimeMessage(type, params) 广播，
                //   已注册的实例 handler（构造时注册的 onRimeMessage）会自行刷新 statusCached 等缓存。
                Thread restore = new Thread(() -> {
                    try {
                        joinRimeMaintenance();
                        synchronized (Rime.class) {
                            // 判空必须严谨：空串 / 纯空白 / 以 . 开头（.default 之类占位）一律不选，
                            // 否则等于主动把用户方案换成空。
                            if (schema != null) {
                                String s = schema.trim();
                                if (!s.isEmpty() && !s.startsWith(".")) selectRimeSchema(s);
                            }
                            setRimeOption("ascii_mode", ascii);
                            broadcastCurrentStatus();
                            broadcastResponse();
                        }
                    } catch (RuntimeException | LinkageError e) {
                        Log.e("UserDataSync", "同步后恢复输入会话失败", e);
                    }
                }, "rime-sync-restore");
                restore.setDaemon(true);
                restore.start();
            }
            else operations.finish(operation.id, false, "同步未启动，引擎正在维护，请稍后重试");
            return started;
        } catch (RuntimeException | LinkageError e) {
            operations.finish(operation.id, false, "用户词库同步未能启动：" + e);
            throw e;
        }
    }

    /**
     * 静态路径用的「发布当前状态」。
     * <p>
     * 实例方法 {@code publishCurrentStatus(status)} 做两件事：广播 StatusMessage(7) 与
     * SchemaMessage 文本(1)，但它带 {@code isReady()} 守卫，而 {@code isReady()} 是实例方法、
     * 依赖 {@code lifecycleImpl}，静态上下文取不到。
     * <p>
     * 这里刻意不做守卫：静态路径刚 join 完维护线程，此刻没有可用的实例生命周期可判断。
     * 广播出去之后，真正决定要不要采纳的是已注册的实例 handler（{@code onRimeMessage}），
     * 它内部自己有 {@code isReady()} 与 {@code closing} 检查，不该采纳时会自行丢弃。
     * 职责因此清晰：静态只负责「把最新状态告诉所有人」，采纳与否交给实例。
     */
    private static void broadcastCurrentStatus() {
        RimeProto.Status status = readCurrentStatus();
        if (status == null || TextUtils.isEmpty(status.getSchemaId())) return;
        handleRimeMessage(7, new Object[]{status});
        String name = TextUtils.isEmpty(status.getSchemaName())
                ? status.getSchemaId() : status.getSchemaName();
        handleRimeMessage(1, new Object[]{status.getSchemaId() + "/" + name});
    }

    /**
     * 静态路径用的「刷新一次输入响应」。
     * <p>
     * 等价于实例的 {@code emitResponse()}：把 commit / composition / menu(或候选) / status
     * 依次广播出去。同步期间引擎维护、会话被清空，结束后必须重新发一轮，
     * 否则界面会残留同步前的组合状态。同样只走静态 {@code handleRimeMessage}。
     */
    private static void broadcastResponse() {
        handleRimeMessage(4, new Object[]{getRimeCommit()});
        RimeProto.Context context = getRimeContext();
        if (context != null) handleRimeMessage(5, new Object[]{context.getComposition()});
        if (getRimeOption("paging_mode")) {
            if (context != null) handleRimeMessage(6, new Object[]{context.getMenu()});
        } else {
            CandidateItem[] candidates = getRimeCandidates(0, 1);
            if (candidates != null) {
                handleRimeMessage(8, new Object[]{candidates.length, candidates});
            }
        }
        handleRimeMessage(7, new Object[]{getRimeStatus()});
    }

    /** {@link #queryMaintenanceState()} 的返回值：维护线程仍在跑。 */
    public static final int MAINTENANCE_BUSY = 1;
    /** 维护线程已退出，引擎空闲。 */
    public static final int MAINTENANCE_IDLE = 0;
    /**
     * 查不到状态。两种情况：native 库是旧的（没有这个方法），或者引擎还没初始化。
     * 调用方必须把它当成「未知」，不能当成「已完成」。
     */
    public static final int MAINTENANCE_UNKNOWN = -1;

    /**
     * 引擎是否仍在维护（部署/同步任务的 native 工作线程还没退出）。
     * <p>
     * 这个查询是必须的：sync_user_data() 的返回值只代表「任务已排入队列并成功启动维护线程」，
     * 真正的同步工作在 std::async 出来的维护线程里跑（librime deployer.cc 的 StartWork），
     * 那句 return work_.valid() 在同步连文件都还没开始拷的时候就已经返回 true 了。
     * 想判断「是否真的同步完了」，只能看维护模式有没有退出：
     * IsMaintenanceMode() = maintenance_mode_ && IsWorking()。
     * <p>
     * 维护期间 native 的 session() 恒返回 0，任何键处理/取上下文都是空结果，
     * 所以调用方在拿到 {@link #MAINTENANCE_IDLE} 之前不应该继续往下走。
     *
     * @return {@link #MAINTENANCE_BUSY} / {@link #MAINTENANCE_IDLE} / {@link #MAINTENANCE_UNKNOWN}
     */
    public static int queryMaintenanceState() {
        try {
            return nativeIsMaintenanceMode() ? MAINTENANCE_BUSY : MAINTENANCE_IDLE;
        } catch (RuntimeException | LinkageError e) {
            // 最常见的是 UnsatisfiedLinkError：Java 侧更新了、.so 还是旧的。
            // 这里必须返回 UNKNOWN 而不是 IDLE —— 谎报「空闲」会让调用方
            // 在同步刚开始时就以为完成了。
            Log.w("rime", "Unable to query maintenance state", e);
            return MAINTENANCE_UNKNOWN;
        }
    }

    private static native boolean nativeIsMaintenanceMode();

    private static native boolean syncRimeUserDataForOperation(long operationId);
    private static native int getRimeMaintenanceState(long operationId);
    private static native void joinRimeMaintenance();
    private static native String getRimeSyncDirectory();

    // input
    public static synchronized native boolean processRimeKey(
            int keycode,
            int mask
    );

    public static synchronized native boolean commitRimeComposition();

    public static synchronized native void clearRimeComposition();

    // output
    public static synchronized native RimeProto.Commit getRimeCommit();

    public static synchronized native RimeProto.Context getRimeContext();

    public static synchronized native RimeProto.Status getRimeStatus();

    // runtime options
    public static synchronized native void setRimeOption(
            String option,
            boolean value
    );

    public static synchronized native boolean getRimeOption(String option);

    // runtime properties：字符串键值对，Java ↔ librime ↔ librime-lua 的数据通道。
    // Lua 侧用 context:get_property(key) / context:set_property(key, value) 读写同一份数据。
    public static native void setRimeProperty(
            String prop,
            String value
    );

    public static native String getRimeProperty(String prop);

    public static synchronized native SchemaItem[] getRimeSchemaList();

    public static synchronized native String getCurrentRimeSchema();

    public static synchronized native boolean selectRimeSchema(String schemaId);

    // testing
    public static synchronized native boolean simulateRimeKeySequence(String keySequence);

    public static synchronized native String getRimeRawInput();

    public static synchronized native int getRimeCaretPos();

    public static synchronized native void setRimeCaretPos(int caretPos);

    public static synchronized native boolean selectRimeCandidateOnCurrentPage(int index);

    public static synchronized native boolean deleteRimeCandidateOnCurrentPage(int index);

    public static synchronized native boolean selectRimeCandidate(int index);

    public static synchronized native boolean forgetRimeCandidate(int index);

    public static synchronized native boolean changeRimeCandidatePage(boolean backward);

    public static synchronized native boolean highlightRimeCandidate(int index);

    public static synchronized native int getHighlightRimeCandidate();

    public static synchronized native SchemaItem[] getAvailableRimeSchemaList();

    public static synchronized native SchemaItem[] getSelectedRimeSchemaList();

    public static synchronized native boolean selectRimeSchemas(String[] schemaIds);

    public static synchronized native CandidateItem[] getRimeCandidates(
            int startIndex,
            int limit
    );

    public String getComposingText() {
        RimeProto.Context.Composition cc = getCompositionCached();
        if(cc!=null)
           return cc.getCommitTextPreview();
        return "";
    }


    @FunctionalInterface
    public interface Consumer<T> {

        /**
         * Performs this operation on the given argument.
         *
         * @param t the input argument
         */
        void accept(T t);

        /**
         * Returns a composed {@code Consumer} that performs, in sequence, this
         * operation followed by the {@code after} operation. If performing either
         * operation throws an exception, it is relayed to the caller of the
         * composed operation.  If performing this operation throws an exception,
         * the {@code after} operation will not be performed.
         *
         * @param after the operation to perform after this operation
         * @return a composed {@code Consumer} that performs in sequence this
         * operation followed by the {@code after} operation
         * @throws NullPointerException if {@code after} is null
         */
        default Consumer<T> andThen(Consumer<? super T> after) {
            Objects.requireNonNull(after);
            return (T t) -> {
                accept(t);
                after.accept(t);
            };
        }
    }

    public static void registerRimeMessageHandler(Consumer<RimeMessage<?>> handler) {
        rimeMessageHandlers.addIfAbsent(handler);
    }

    public static void unregisterRimeMessageHandler(Consumer<RimeMessage<?>> handler) {
         rimeMessageHandlers.remove(handler);
    }

    public static void unregisterAllRimeMessageHandlers() {
        rimeMessageHandlers.clear();
    }
}
