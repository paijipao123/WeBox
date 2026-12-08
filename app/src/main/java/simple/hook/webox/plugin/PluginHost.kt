package simple.hook.webox.plugin

import bsh.Interpreter
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hd.wauxv.data.bean.ConversationBean
import me.hd.wauxv.data.bean.MsgInfoBean
import me.hd.wauxv.data.bean.PayMsgBean
import me.hd.wauxv.data.bean.RedPacketBean
import org.json.JSONObject
import simple.hook.webox.core.CurrentConversation
import simple.hook.webox.core.DbCapture
import simple.hook.webox.core.DexResolver
import simple.hook.webox.core.Logger
import simple.hook.webox.core.MsgInfoModel
import simple.hook.webox.core.Reflect
import simple.hook.webox.core.SelfInfo
import simple.hook.webox.core.Targets
import simple.hook.webox.core.WeChatEventExt
import simple.hook.webox.core.WeChatRedPacket
import simple.hook.webox.core.WeChatSnsGuard
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 生态插件宿主:扫描插件目录 → 为每个插件建独立 BeanShell 解释器 →
 * 注入全局变量与 API prelude → 执行 main.java → 分发生命周期与消息回调。
 *
 * 目录与启停约定与 生态一致:
 * - 主插件根目录在微信私有目录 files/WeBox/plugins/<插件目录>/(沿用既有生态的放法,
 *   不受存储重定向隔离影响);/storage/emulated/0/WeBox/plugins 为备用根目录,
 *   两处合并扫描,同名插件以私有目录为准(见 PluginScanner);
 * - 每插件含 info.prop + main.java;目录里存在 disabled.flag 表示禁用;
 * - 插件配置落在各自目录的 config.prop。
 *
 * 回调调用方式参考 Ujhhgtg/WeKit 的 JavaEngine(nameSpace.getMethod + invoke)。
 */
object PluginHost {

    /** 宿主(微信)版本信息,由 HookEntry 在初始化时填入,供全局变量 hostVerName/hostVerCode。 */
    @Volatile var hostVerName: String = ""
    @Volatile var hostVerCode: Int = 0

    private var hostLoader: ClassLoader? = null
    private var resolver: DexResolver? = null

    class LoadedPlugin(
        val entry: PluginEntry,
        val interpreter: Interpreter,
        val bridge: ApiBridge,
        val config: PluginConfig
    ) {
        /** 该插件注册的全部 hook,onUnload 后由宿主兜底卸载。 */
        val handles: MutableSet<HookHandle> = ConcurrentHashMap.newKeySet()
        /**
         * 事件分发回调的串行锁(解释器非线程安全):onHandleMsg /
         * onClickSendBtn / onMemberChange / onNewFriend / openSettings
         * 共用它串行。生命周期回调(onLoad/onUnload)**不**用这把锁——
         * 锁模型见 invokeCallbackInternal 上方的说明。
         */
        val dispatchLock = Any()

        /**
         * 该插件是否声明了 onBindChatItem(第七批):首次分发时按
         * 命名空间探测并缓存(插件方法表在加载后即固定,运行时再
         * eval 新增方法的极端情况不刷新此标记)。
         */
        @Volatile
        var bindChatItemDeclared: Boolean? = null

        /** 该插件是否声明了 onBindConversationItem(第九批 G,探测/缓存同上)。 */
        @Volatile
        var bindConversationItemDeclared: Boolean? = null

        /** 该插件是否声明了 onProfilePage(第九批 G,探测/缓存同上)。 */
        @Volatile
        var profilePageDeclared: Boolean? = null
    }

    private val plugins = ConcurrentHashMap<String, LoadedPlugin>()

    // ---- 宿主 UI 锚点(插件面板该开在哪个窗口) ----
    // 平板微信是双栏布局,插件用 getTopActivity() 自己找顶层
    // Activity 会找错栏(面板开到左栏去)。插件管理弹窗显示时
    // 由 SettingsInjector 把宿主 Activity 记进来,ApiBridge
    // .getTopActivity() 优先返回它;Activity 已销毁自动失效。
    @Volatile
    private var uiHostActivityRef: java.lang.ref.WeakReference<android.app.Activity>? = null

    fun setUiHostActivity(activity: android.app.Activity?) {
        uiHostActivityRef = activity?.let { java.lang.ref.WeakReference(it) }
    }

    fun uiHostActivity(): android.app.Activity? {
        val activity = uiHostActivityRef?.get() ?: return null
        return if (activity.isFinishing || activity.isDestroyed) null else activity
    }

    /**
     * 当前最上层 Activity:宿主 UI 锚点优先,没有锚点时回退
     * ActivityThread 扫描(与 ApiBridge.getTopActivity 同语义)。
     * 锚点会被管理弹窗的 dismiss 清掉,而导入后重开管理弹窗的
     * 时序里旧弹窗的 dismiss 可能晚到、把新锚点误清——只认锚点
     * 的调用方(openMyPage)就会静默失败,故必须带回退。
     */
    fun resolveTopActivity(): android.app.Activity? {
        uiHostActivity()?.let { return it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
                .getMethod("currentActivityThread").invoke(null) ?: return null
            @Suppress("UNCHECKED_CAST")
            val activities = Reflect.getField(at, "mActivities") as? Map<Any, Any>
                ?: return null
            for (record in activities.values) {
                val paused = Reflect.getField(record, "paused") as? Boolean ?: true
                if (!paused) {
                    return Reflect.getField(record, "activity") as? android.app.Activity
                }
            }
            null
        }.getOrNull()
    }

    // ---- 插件整页打开通道(双模式:小面板 / 整页) ----
    // 整页的宿主 UI 在 SettingsInjector 里,它挂载时把打开函数注册
    // 进来;插件侧经 ApiBridge.openMyPage() 调到这里,实现"面板里
    // 点按钮跳整页"(插件自己决定何时升级到整页)。
    @Volatile
    var pageOpener: ((String) -> Boolean)? = null

    /** 打开指定插件的整页界面;宿主 UI 未就绪/插件没整页返回 false。 */
    fun openPluginPage(id: String): Boolean =
        runCatching { pageOpener?.invoke(id) ?: false }.getOrDefault(false)

    // ---- 插件加载线程 ----
    /**
     * 插件加载/卸载专用单线程:eval + onLoad/onUnload 全部在这里串行执行。
     * 背景:触发加载的入口分散在主线程(设置页开关/导入后重载)、消息回调
     * 线程(插件自调 reloadPlugin)与宿主启动线程上;在主线程同步 eval 大
     * 插件+跑联系人查询这类重活会直接 ANR(真机已实证),故所有加载动作
     * 收口到这条线程,调用方只提交不等完成。单线程串行也保证同一插件的
     * 加载/卸载/重载不会并发交错。回调分发(onHandleMsg 等)不在此列,
     * 仍在各自的触发线程上执行,只按 per-plugin 的 dispatchLock 串行
     * (与生命周期回调分开的锁,模型见 invokeCallbackInternal 上方)。
     */
    private val loaderThreadRef = AtomicReference<Thread?>()
    private val loaderExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WeBox-PluginLoader").also {
            it.isDaemon = true
            loaderThreadRef.set(it)
        }
    }

    private fun isLoaderThread(): Boolean = Thread.currentThread() === loaderThreadRef.get()

    /** 在加载线程上执行 [block];已在加载线程时直接内联(避免自提交死等)。 */
    private fun runOnLoader(block: () -> Unit) {
        if (isLoaderThread()) {
            block()
        } else {
            loaderExecutor.execute {
                runCatching { block() }
                    .onFailure { Logger.e("PluginHost: 加载线程任务失败", it) }
            }
        }
    }

    fun init(classLoader: ClassLoader, dexResolver: DexResolver?) {
        hostLoader = classLoader
        resolver = dexResolver
        // 注册 dex 桥:让补丁版 bsh 在 ART 上能定义脚本类(见 DexClassBridge)
        DexClassBridge.register()
        // 系统事件监听(第十批:剪贴板/屏幕/网络/电量 → 插件回调);
        // hostApp 未就绪时内部会延迟重试,不会硬崩
        WeChatEventExt.install()
        // 朋友圈删除分发(第十一批):WeChatSnsGuard 在删除瞬间抓的
        // 快照经这里转成插件回调 onSnsDelete / onSnsCommentDelete
        WeChatSnsGuard.snsDeleteListener = { id, snap -> dispatchSnsDelete(id, snap) }
        WeChatSnsGuard.snsCommentDeleteListener = { id, snap ->
            dispatchSnsCommentDelete(id, snap)
        }
        // 第十四批回调面:新帖入缓存 / 会话切换 / 输入文本变化
        WeChatSnsGuard.snsInsertListener = { id, snap -> dispatchSnsNewPost(id, snap) }
        CurrentConversation.talkerListener = { talker -> dispatchChatSwitch(talker) }
        CurrentConversation.inputTextListener = { text -> dispatchInputTextChange(text) }
        // 收款消息分发(onRecvPayMsg):init 在 Targets 定位完成后才被
        // HookEntry 调用,此时 payMsgMethod 已就绪(挂载点同 WeKit
        // JavaScriptingHook:分发方法的 beforeHook)
        hookPayMsg()
    }

    @Volatile
    private var payMsgHooked = false

    /** 挂载收款消息分发:取分发方法 args[0] 反射成 PayMsgBean 后分发给插件。 */
    private fun hookPayMsg() {
        if (payMsgHooked) return
        val method = Targets.payMsgMethod ?: run {
            Logger.i("PluginHost: 收款消息方法未定位,onRecvPayMsg 不可用")
            return
        }
        runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val origin = param.args.getOrNull(0) ?: return
                    runCatching { dispatchRecvPayMsg(PayMsgBean(origin)) }
                        .onFailure { Logger.w("PluginHost: onRecvPayMsg 分发异常: $it") }
                }
            })
            payMsgHooked = true
            Logger.i("PluginHost: 收款消息分发已挂载($method)")
        }.onFailure { Logger.e("PluginHost: 收款消息挂载失败", it) }
    }

    fun isLoaded(id: String): Boolean = plugins.containsKey(id)
    fun loadedIds(): Set<String> = plugins.keys.toSet()

    // ---- 加载 / 卸载(公开入口只提交到加载线程,实际干活在 do* 里) ----

    fun loadAll() {
        runOnLoader { doLoadAll() }
    }

    private fun doLoadAll() {
        val entries = PluginScanner.scan()
        Logger.i("PluginHost: 扫描到 ${entries.size} 个插件")
        entries.filter { it.enabled }.forEach { entry ->
            runCatching { doLoadPlugin(entry) }
                .onFailure { Logger.e("PluginHost: 加载插件 ${entry.id} 失败", it) }
        }
    }

    fun loadPlugin(entry: PluginEntry) {
        runOnLoader { doLoadPlugin(entry) }
    }

    private fun doLoadPlugin(entry: PluginEntry) {
        val loader = hostLoader ?: run {
            Logger.w("PluginHost: 宿主未初始化,跳过 ${entry.id}")
            return
        }
        if (plugins.containsKey(entry.id)) doUnloadPlugin(entry.id)

        val mainFile = File(entry.dir, "main.java")
        val content = mainFile.readText()
        val config = PluginConfig(entry.dir)
        val interpreter = Interpreter()
        // bsh 2.0b6 没有 addClassLoader:用组合加载器(父=模块自身,委托含宿主)
        // 顶替,让脚本既能加载模块类、宿主(微信)类,也能加载 loadJar/loadDex 的包
        val compositeLoader = CompositeClassLoader(javaClass.classLoader ?: loader)
        compositeLoader.add(loader)
        // dex 桥聚合器挂为委托:bsh 生成的脚本类经它按名可查(见 DexClassBridge)
        DexClassBridge.register()
        DexClassBridge.aggregatorFor(compositeLoader)
        runCatching { interpreter.setClassLoader(compositeLoader) }
        val loadedRef = arrayOfNulls<LoadedPlugin>(1)
        val bridge = ApiBridge(
            pluginId = entry.id,
            pluginDir = entry.dir,
            config = config,
            hostLoader = loader,
            resolver = resolver,
            interpreterProvider = { loadedRef[0]?.interpreter },
            onHookRegistered = { h -> loadedRef[0]?.handles?.add(h) },
            onAddClassLoader = { cl -> compositeLoader.add(cl) }
        )
        val loaded = LoadedPlugin(entry, interpreter, bridge, config)
        loadedRef[0] = loaded

        initNameSpace(interpreter, entry, bridge)
        interpreter.eval(PRELUDE)
        // main.java 先过 脚本方言预处理器(lambda/${} 插值),失败自动回退原始源码
        DialectPreprocessor.evalCompat(interpreter, content, "${entry.id}/main.java")

        // 先执行 onLoad 再注册进 plugins 表:onLoad 完成前插件对分发
        // 不可见,保证 onLoad(加载线程、无锁)与分发回调(dispatchLock)
        // 永不并发触碰同一解释器(锁模型见 invokeCallbackInternal 上方)。
        invokeLifecycleCallback(loaded, "onLoad", emptyArray(), emptyArray())
        plugins[entry.id] = loaded
        Logger.i("PluginHost: 插件已加载 ${entry.id} (${entry.info.name})")
    }

    fun unloadPlugin(id: String) {
        runOnLoader { doUnloadPlugin(id) }
    }

    private fun doUnloadPlugin(id: String) {
        val loaded = plugins.remove(id) ?: return
        // 已从 plugins 表摘除,不会再有新分发进来;拿 dispatchLock 等
        // 在途分发排空后再执行 onUnload,保证不与分发并发触碰解释器。
        synchronized(loaded.dispatchLock) {
            rawInvokeCallback(loaded, "onUnload", emptyArray(), emptyArray())
        }
        // 第十五批兜底:回收该插件经桥登记的资源(延时/周期任务、进度
        // 对话框、目录监听),插件自己没关干净的不留残留回调。
        runCatching { loaded.bridge.cleanupOnUnload() }
            .onFailure { Logger.e("PluginHost: 卸载资源清理 $id 失败", it) }
        // 服务注册表同步摘除:不摘的话 hasService 对已卸载插件说谎,
        // 且插件重载后从未在新版本注册过的旧服务会"复活"被调到
        serviceRegistry.remove(id)
        // 兜底:插件自己没卸干净的 hook 由宿主强制卸载
        loaded.handles.forEach { it.unhook() }
        loaded.handles.clear()
        Logger.i("PluginHost: 插件已卸载 $id")
    }

    /**
     * 重载:在加载线程上串行执行卸载+加载。
     * @return true 表示插件存在且已启用、重载已安排(不等加载完成);
     * 插件不存在或被禁用返回 false。旧实现是同步执行完才返回,调用方
     * (设置页主线程/插件回调线程)会被 eval 堵住,故改异步语义。
     */
    fun reloadPlugin(id: String): Boolean {
        val entry = PluginScanner.scan().firstOrNull { it.id == id } ?: return false
        if (!entry.enabled) return false
        runOnLoader {
            doUnloadPlugin(id)
            runCatching { doLoadPlugin(entry) }
                .onFailure { Logger.e("PluginHost: 重载插件 $id 失败", it) }
        }
        return true
    }

    /** 启停(设置页调用):写 disabled.flag(轻量,调用线程同步做),加载/卸载提交到加载线程。 */
    fun setEnabled(id: String, enabled: Boolean) {
        val entry = PluginScanner.scan().firstOrNull { it.id == id } ?: return
        PluginScanner.setEnabled(entry.dir, enabled)
        if (enabled) {
            if (hostLoader != null && !isLoaded(id)) {
                loadPlugin(entry.copy(enabled = true))
            }
        } else {
            unloadPlugin(id)
        }
    }

    /**
     * 调用插件的 openSettings(设置页「插件设置」按钮)。返回是否成功触发。
     * 注意:此入口特意**不**走加载线程——它由设置页在主线程调用,插件的
     * 设置 UI 预期在主线程弹,保持既有行为。回调本身走 dispatchLock 与
     * 消息分发串行(同一解释器不能并发执行)。
     */
    fun openSettings(id: String): Boolean {
        val loaded = plugins[id] ?: return false
        return invokeCallback(loaded, "openSettings", emptyArray(), emptyArray())
    }

    /**
     * 供 ApiBridge 的 Java 侧监听器回调插件方法(插件 UI 的点击等事件):
     * 走与 openSettings 相同的健康路径(method.invoke 带真 interpreter)。
     * 脚本对象转接口((X) this)在 Android 上经 java.lang.reflect.Proxy 分发时
     * interpreter 为 null,方法内一赋值就 NPE 闪退(2026-11-29 真机实证),
     * 故点击一律经此入口,不要在插件里用 (Listener) this。
     */
    fun invokePluginMethod(
        pluginId: String,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Boolean {
        val loaded = plugins[pluginId] ?: return false
        return invokeCallback(loaded, name, args, types)
    }

    /**
     * 签名回退链专用三态版:0=插件/方法不存在,1=已调用,2=方法存在
     * 但执行抛异常。回退链只在 0 时才试下一个签名,避免带参版抛异常
     * 后无参版被连带执行(见 rawInvokeCallbackFull 的说明)。
     */
    fun invokePluginMethodStrict(
        pluginId: String,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Int {
        val loaded = plugins[pluginId] ?: return 0
        val r = synchronized(loaded.dispatchLock) {
            rawInvokeCallbackFull(loaded, name, args, types)
        }
        return when (r) {
            NOT_FOUND -> 0
            THREW -> 2
            else -> 1
        }
    }

    private fun initNameSpace(interpreter: Interpreter, entry: PluginEntry, bridge: ApiBridge) {
        val app = DexResolver.hostApp()
        val cacheDir = File(app?.cacheDir, "webox_plugins/${entry.id}").apply { mkdirs() }
        with(interpreter) {
            set("__webox", bridge)
            set("hostContext", app)
            set("hostVerName", hostVerName)
            set("hostVerCode", hostVerCode)
            set("hostVerClient", "")
            set("moduleVer", 1)
            set("cacheDir", cacheDir.absolutePath)
            set("pluginDir", entry.dir.absolutePath)
            set("pluginId", entry.id)
            set("pluginName", entry.info.name)
            set("pluginAuthor", entry.info.author ?: "")
            set("pluginVersion", entry.info.version ?: "")
            set("pluginUpdateTime", entry.info.updateTime ?: "")
            set("myWxId", runCatching { SelfInfo.wxId }.getOrDefault(""))
        }
    }

    // ---- 回调分发 ----

    fun dispatchHandleMsg(model: MsgInfoModel) {
        if (plugins.isEmpty()) return
        val bean = MsgInfoBean(model)
        // 第八批:红包消息额外分发 onRecvRedPacket(类型判定与解析
        // 在 WeChatRedPacket,口径同 WeKit MessageType.isRedPacket)
        if (bean.isRedBag()) {
            runCatching { WeChatRedPacket.beanFrom(model) }
                .getOrNull()?.let { dispatchRecvRedPacket(it) }
        }
        plugins.values.forEach { loaded ->
            val ok = invokeCallback(
                loaded, "onHandleMsg",
                arrayOf(bean),
                arrayOf<Class<*>>(Any::class.java)
            ) || invokeCallback(
                loaded, "onHandleMsg",
                arrayOf(bean),
                arrayOf<Class<*>>(MsgInfoBean::class.java)
            )
            if (!ok) {
                // 插件没定义 onHandleMsg 是常态,不打日志
            }
        }
    }

    /** @return 任一插件要求拦截本次发送时为 true。 */
    fun dispatchClickSendBtn(text: String): Boolean {
        var intercept = false
        plugins.values.forEach { loaded ->
            val result = invokeCallbackWithResult(
                loaded, "onClickSendBtn",
                arrayOf(text),
                arrayOf<Class<*>>(String::class.java)
            )
            if (result == true) intercept = true
        }
        return intercept
    }

    fun dispatchMemberChange(type: String, groupWxid: String, userWxid: String) {
        val userName = displayName(userWxid)
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onMemberChange",
                arrayOf(type, groupWxid, userWxid, userName),
                arrayOf(String::class.java, String::class.java, String::class.java, String::class.java)
            )
        }
    }

    fun dispatchNewFriend(wxid: String, ticket: String, scene: Int, rawContent: String) {
        val info = JSONObject()
        fun attr(name: String): String {
            Regex("$name\\s*=\\s*\"([^\"]*)\"").find(rawContent)?.let { return it.groupValues[1] }
            Regex("<$name>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$name>").find(rawContent)?.let { return it.groupValues[1] }
            return ""
        }
        listOf("fromnickname", "content", "country", "province", "city", "sign", "sex", "alias")
            .forEach { k ->
                val v = attr(if (k == "fromnickname") "fromnickname" else k)
                if (v.isNotEmpty()) info.put(if (k == "fromnickname") "fromNickname" else k, v)
            }
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onNewFriend",
                arrayOf(wxid, ticket, scene, info),
                arrayOf(String::class.java, String::class.java, Integer.TYPE, JSONObject::class.java)
            )
        }
    }

    /** 分发红包消息回调:onRecvRedPacket(redPacketBean)(第八批)。 */
    fun dispatchRecvRedPacket(bean: RedPacketBean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onRecvRedPacket",
                    arrayOf(bean), arrayOf<Class<*>>(Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onRecvRedPacket",
                    arrayOf(bean), arrayOf(RedPacketBean::class.java)
                )
            }
        }
    }

    /** 分发收款消息回调:onRecvPayMsg(payMsgBean)。 */
    fun dispatchRecvPayMsg(bean: PayMsgBean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onRecvPayMsg",
                    arrayOf(bean), arrayOf<Class<*>>(Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onRecvPayMsg",
                    arrayOf(bean), arrayOf(PayMsgBean::class.java)
                )
            }
        }
    }

    // ---- 第十批:全局共享 KV / 插件间广播 / 系统事件分发 / 跨插件调用 ----

    /**
     * 全局共享 KV:所有插件共用一张表(进程内 ConcurrentHashMap),
     * 给插件间传状态用;插件私有配置仍走各自的 PluginConfig。
     * value 为 null 的 set 等价 remove(ConcurrentHashMap 不存 null)。
     */
    private val sharedKv = ConcurrentHashMap<String, Any>()

    fun setSharedValue(key: String, value: Any?) {
        if (value == null) sharedKv.remove(key) else sharedKv[key] = value
    }

    fun getSharedValue(key: String): Any? = sharedKv[key]

    fun removeSharedValue(key: String): Any? = sharedKv.remove(key)

    fun sharedKeys(): Set<String> = sharedKv.keys.toSet()

    fun clearSharedValues() {
        sharedKv.clear()
    }

    /** 插件间广播入口:除发送方外,所有已加载插件都会收到 onPluginBroadcast。 */
    fun broadcastToPlugins(fromId: String, action: String, data: Any?) {
        dispatchPluginBroadcast(fromId, action, data)
    }

    /** 分发 onPluginBroadcast(fromId, action, data);发送方不收自己的广播。 */
    fun dispatchPluginBroadcast(fromId: String, action: String, data: Any?) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (loaded.entry.id == fromId) return@forEach
            invokeCallback(
                loaded, "onPluginBroadcast",
                arrayOf(fromId, action, data),
                arrayOf(String::class.java, String::class.java, Any::class.java)
            )
        }
    }

    /** 分发 onClipboardChange(text):剪贴板主剪辑变化(WeChatEventExt 触发)。 */
    fun dispatchClipboardChange(text: String) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onClipboardChange",
                arrayOf(text), arrayOf<Class<*>>(String::class.java)
            )
        }
    }

    /** 分发 onScreenOn():屏幕点亮。 */
    fun dispatchScreenOn() {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(loaded, "onScreenOn", emptyArray(), emptyArray())
        }
    }

    /** 分发 onScreenOff():屏幕熄灭。 */
    fun dispatchScreenOff() {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(loaded, "onScreenOff", emptyArray(), emptyArray())
        }
    }

    /** 分发 onNetworkChange(type):网络类型变化(wifi/mobile/none/other)。 */
    fun dispatchNetworkChange(type: String) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onNetworkChange",
                arrayOf(type), arrayOf<Class<*>>(String::class.java)
            )
        }
    }

    /** 分发 onSnsDelete(snsId, snapshot):一条朋友圈被删除(第十一批,快照为删除瞬间的整行 Map)。 */
    fun dispatchSnsDelete(snsId: Long, snapshot: Map<String, Any?>) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onSnsDelete",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(java.lang.Long.TYPE, Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onSnsDelete",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(Any::class.java, Any::class.java)
                )
            }
        }
    }

    /** 分发 onSnsCommentDelete(snsId, snapshot):一条朋友圈评论被删除(第十一批,快照含 contentText)。 */
    fun dispatchSnsCommentDelete(snsId: Long, snapshot: Map<String, Any?>) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onSnsCommentDelete",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(java.lang.Long.TYPE, Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onSnsCommentDelete",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(Any::class.java, Any::class.java)
                )
            }
        }
    }

    // ===== 第十四批:新回调分发 =====

    /** 分发 onSnsNewPost(snsId, snapshot):一条新朋友圈首次入缓存。 */
    fun dispatchSnsNewPost(snsId: Long, snapshot: Map<String, Any?>) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!invokeCallback(
                    loaded, "onSnsNewPost",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(java.lang.Long.TYPE, Any::class.java)
                )
            ) {
                invokeCallback(
                    loaded, "onSnsNewPost",
                    arrayOf(snsId, snapshot),
                    arrayOf<Class<*>>(Any::class.java, Any::class.java)
                )
            }
        }
    }

    @Volatile
    private var lastChatTalker: String = ""

    /** 会话切换:先给旧会话发 onChatExit,再给新会话发 onChatEnter。 */
    fun dispatchChatSwitch(talker: String) {
        if (plugins.isEmpty()) return
        val old = lastChatTalker
        lastChatTalker = talker
        if (old.isNotEmpty() && old != talker) {
            plugins.values.forEach { loaded ->
                invokeCallback(
                    loaded, "onChatExit",
                    arrayOf(old), arrayOf<Class<*>>(String::class.java)
                )
            }
        }
        if (talker.isNotEmpty()) {
            plugins.values.forEach { loaded ->
                invokeCallback(
                    loaded, "onChatEnter",
                    arrayOf(talker), arrayOf<Class<*>>(String::class.java)
                )
            }
        }
    }

    /** 分发 onInputTextChange(text):聊天输入框文本变化(300ms 去抖后)。 */
    fun dispatchInputTextChange(text: String) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onInputTextChange",
                arrayOf(text), arrayOf<Class<*>>(String::class.java)
            )
        }
    }

    /** 分发 onConfigChange(key):仅目标插件自己的配置被 put 时触发。 */
    fun dispatchConfigChange(pluginId: String, key: String) {
        val loaded = plugins[pluginId] ?: return
        invokeCallback(
            loaded, "onConfigChange",
            arrayOf(key), arrayOf<Class<*>>(String::class.java)
        )
    }

    /** 分发 onPageShow():仅该插件自己的整页被打开时触发。 */
    fun dispatchPluginPageShow(pluginId: String) {
        val loaded = plugins[pluginId] ?: return
        invokeCallback(loaded, "onPageShow", emptyArray(), emptyArray())
    }

    /** 分发 onPageHide():仅该插件自己的整页被关闭时触发。 */
    fun dispatchPluginPageHide(pluginId: String) {
        val loaded = plugins[pluginId] ?: return
        invokeCallback(loaded, "onPageHide", emptyArray(), emptyArray())
    }

    // ===== 第十四批:插件间服务注册表 =====
    // 插件用 registerService(name, methodName) 把自己的一个脚本方法
    // 登记为可被其它插件 callService 调用的服务;宿主只存方法名,
    // 调用走 invokePluginMethod 的健康路径。

    private val serviceRegistry =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, String>>()

    fun registerService(pluginId: String, name: String, method: String): Boolean {
        if (name.isEmpty() || method.isEmpty()) return false
        val per = serviceRegistry.getOrPut(pluginId) {
            java.util.concurrent.ConcurrentHashMap()
        }
        per[name] = method
        return true
    }

    fun unregisterService(pluginId: String, name: String): Boolean =
        serviceRegistry[pluginId]?.remove(name) != null

    fun serviceMethod(pluginId: String, name: String): String? =
        serviceRegistry[pluginId]?.get(name)

    fun serviceNames(pluginId: String): List<String> =
        serviceRegistry[pluginId]?.keys?.toList() ?: emptyList()

    /** 分发 onBatteryChange(level, isCharging):电量百分比/充电态变化。 */
    fun dispatchBatteryChange(level: Int, charging: Boolean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            invokeCallback(
                loaded, "onBatteryChange",
                arrayOf(level, charging),
                arrayOf(Integer.TYPE, java.lang.Boolean.TYPE)
            )
        }
    }

    /**
     * 跨插件方法调用:在目标插件解释器里调用其全局方法并回传结果。
     * 签名匹配先按全 Object 试(脚本无类型参数最常见),未命中再按
     * 实参运行时类型试;目标未加载/方法不存在/执行失败返回 null
     * (失败细节在 rawInvokeCallback 里已打日志)。走目标插件的
     * dispatchLock,与它的事件分发串行。
     */
    fun callPluginMethod(pluginId: String, method: String, args: Array<Any?>): Any? {
        val loaded = plugins[pluginId] ?: return null
        val anyTypes: Array<Class<*>> = Array(args.size) { Any::class.java }
        val first = synchronized(loaded.dispatchLock) {
            rawInvokeCallbackFull(loaded, method, args, anyTypes)
        }
        // 命中方法但执行失败:按约定返 null,不再拿真实类型试第二遍
        // (可能命中另一个重载,把副作用再跑一次)
        if (first === THREW) return null
        if (first !== NOT_FOUND) return first
        val realTypes: Array<Class<*>> =
            args.map { it?.javaClass ?: Any::class.java }.toTypedArray()
        if (realTypes.contentEquals(anyTypes)) return null
        val second = synchronized(loaded.dispatchLock) {
            rawInvokeCallbackFull(loaded, method, args, realTypes)
        }
        return if (second === NOT_FOUND || second === THREW) null else second
    }

    // ---- 聊天条目绑定回调分发(第七批聊天界面家族) ----
    /*
     * onBindChatItem(view, msgInfoBean):聊天页每条消息的 item
     * view 绑定完成时由 WeChatChatItemHooks 分发。与其他事件回调
     * 的两点关键差异:
     * - **不走 dispatchLock**:绑定发生在列表滚动的主线程高频路径
     *   上,持锁串行会把慢插件的耗时摊到滚动帧里;且回调契约只许
     *   轻量 view 操作。代价:同一解释器可能与另一线程上的事件
     *   回调并发执行(BeanShell 每次 invoke 有独立调用帧,风险限于
     *   插件自有全局变量的竞态),插件文档已注明不要在此回调里
     *   依赖跨回调共享状态、不要做查库/网络/同步发送等重活。
     * - **先探测后分发**:hasBindChatItemListeners 供挂载层做快速
     *   路径判断——没有任何插件声明该回调时,挂载层连 View/消息
     *   对象的反射解出都不做。探测结果按插件缓存(bindChatItem
     *   Declared),签名形态与 dispatchHandleMsg 同序:先
     *   (Object, Object) 再 (View, MsgInfoBean)。
     */

    private val bindFailCounts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    /** 插件是否声明了 onBindChatItem(结果缓存进 LoadedPlugin)。 */
    private fun declaresBindChatItem(loaded: LoadedPlugin): Boolean {
        loaded.bindChatItemDeclared?.let { return it }
        val declared = runCatching {
            val ns = loaded.interpreter.nameSpace
            ns.getMethod(
                "onBindChatItem",
                arrayOf<Class<*>>(Any::class.java, Any::class.java)
            ) != null || ns.getMethod(
                "onBindChatItem",
                arrayOf<Class<*>>(android.view.View::class.java, MsgInfoBean::class.java)
            ) != null
        }.getOrDefault(false)
        loaded.bindChatItemDeclared = declared
        return declared
    }

    /** 是否有任一已加载插件声明了 onBindChatItem(挂载层快速路径)。 */
    fun hasBindChatItemListeners(): Boolean {
        if (plugins.isEmpty()) return false
        return plugins.values.any { declaresBindChatItem(it) }
    }

    /** 分发 onBindChatItem:只发给声明了该回调的插件,不持 dispatchLock,异常吞掉并按插件节流打日志。 */
    fun dispatchBindChatItem(view: android.view.View, bean: MsgInfoBean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!declaresBindChatItem(loaded)) return@forEach
            runCatching {
                val ns = loaded.interpreter.nameSpace
                val method = ns.getMethod(
                    "onBindChatItem",
                    arrayOf<Class<*>>(Any::class.java, Any::class.java)
                ) ?: ns.getMethod(
                    "onBindChatItem",
                    arrayOf<Class<*>>(android.view.View::class.java, MsgInfoBean::class.java)
                ) ?: return@forEach
                method.invoke(arrayOf(view, bean), loaded.interpreter)
            }.onFailure {
                val counter = bindFailCounts.getOrPut(loaded.entry.id) {
                    java.util.concurrent.atomic.AtomicLong(0)
                }
                val n = counter.incrementAndGet()
                if (n == 1L || n % 100L == 0L) {
                    Logger.e(
                        "PluginHost: 插件 ${loaded.entry.id} 回调 onBindChatItem 执行失败(第 $n 次)",
                        it
                    )
                }
            }
        }
    }

    // ---- 界面美化回调分发(第九批 G:onBindConversationItem / onProfilePage) ----
    /*
     * 与 onBindChatItem 同模型:先探测后分发(挂载层快速路径)、
     * 不走 dispatchLock、异常按插件节流打日志。签名形态与
     * dispatchHandleMsg 同序:先 (Object, ...) 再具体类型。
     * onBindSnsItem(朋友圈条目绑定)未实现:SNS 时间线适配器的
     * 绑定方法在 WeKit/WeChatKit 里均无定位证据(WeKit 的朋友圈
     * 条目处理都从其他 hook 拿到的 View 里反解 SnsInfo,从不挂
     * 适配器绑定点),不硬凑。
     */

    /** 命名空间里是否声明了指定签名组中的任一形态(绑定回调探测共用)。 */
    private fun declaresAny(
        loaded: LoadedPlugin,
        name: String,
        signatures: List<Array<Class<*>>>
    ): Boolean = runCatching {
        val ns = loaded.interpreter.nameSpace
        signatures.any { ns.getMethod(name, it) != null }
    }.getOrDefault(false)

    /** 绑定类回调的实际分发:找到首个命中的签名 invoke,失败节流打日志。 */
    private fun dispatchBindCallback(
        loaded: LoadedPlugin,
        name: String,
        signatures: List<Array<Class<*>>>,
        args: Array<Any?>
    ) {
        runCatching {
            val ns = loaded.interpreter.nameSpace
            val method = signatures.firstNotNullOfOrNull { ns.getMethod(name, it) }
                ?: return
            method.invoke(args, loaded.interpreter)
        }.onFailure {
            val counter = bindFailCounts.getOrPut(loaded.entry.id) {
                java.util.concurrent.atomic.AtomicLong(0)
            }
            val n = counter.incrementAndGet()
            if (n == 1L || n % 100L == 0L) {
                Logger.e("PluginHost: 插件 ${loaded.entry.id} 回调 $name 执行失败(第 $n 次)", it)
            }
        }
    }

    private val bindConversationSignatures: List<Array<Class<*>>> = listOf(
        arrayOf<Class<*>>(Any::class.java, Any::class.java),
        arrayOf<Class<*>>(android.view.View::class.java, ConversationBean::class.java)
    )

    private fun declaresBindConversationItem(loaded: LoadedPlugin): Boolean {
        loaded.bindConversationItemDeclared?.let { return it }
        val declared = declaresAny(loaded, "onBindConversationItem", bindConversationSignatures)
        loaded.bindConversationItemDeclared = declared
        return declared
    }

    /** 是否有任一已加载插件声明了 onBindConversationItem(挂载层快速路径)。 */
    fun hasBindConversationItemListeners(): Boolean {
        if (plugins.isEmpty()) return false
        return plugins.values.any { declaresBindConversationItem(it) }
    }

    /** 分发 onBindConversationItem(view, conversationBean):只发给声明了的插件。 */
    fun dispatchBindConversationItem(view: android.view.View, bean: ConversationBean) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!declaresBindConversationItem(loaded)) return@forEach
            dispatchBindCallback(
                loaded, "onBindConversationItem", bindConversationSignatures, arrayOf(view, bean)
            )
        }
    }

    private val profilePageSignatures: List<Array<Class<*>>> = listOf(
        arrayOf<Class<*>>(Any::class.java),
        arrayOf<Class<*>>(android.view.View::class.java)
    )

    private fun declaresProfilePage(loaded: LoadedPlugin): Boolean {
        loaded.profilePageDeclared?.let { return it }
        val declared = declaresAny(loaded, "onProfilePage", profilePageSignatures)
        loaded.profilePageDeclared = declared
        return declared
    }

    /** 是否有任一已加载插件声明了 onProfilePage(挂载层快速路径)。 */
    fun hasProfilePageListeners(): Boolean {
        if (plugins.isEmpty()) return false
        return plugins.values.any { declaresProfilePage(it) }
    }

    /** 分发 onProfilePage(view):只发给声明了的插件。 */
    fun dispatchProfilePage(view: android.view.View) {
        if (plugins.isEmpty()) return
        plugins.values.forEach { loaded ->
            if (!declaresProfilePage(loaded)) return@forEach
            dispatchBindCallback(loaded, "onProfilePage", profilePageSignatures, arrayOf(view))
        }
    }

    // ---- 插件整页界面托管(第九批 H) ----
    /*
     * 插件约定(二选一,onCreatePage 优先):
     * - onCreatePage():插件自建整页 View 返回,宿主把它嵌入页面容器;
     * - buildPage(container):宿主给一个空容器,插件往里加视图
     *   (若方法本身返回 View 且容器仍为空,则用其返回值)。
     * 调用走 dispatchLock(invokeCallbackWithResult,与 openSettings
     * 同路径同线程——由设置页主线程调用,插件建 View 的线程正确)。
     * 页面内容(调参/存 config)全归插件,宿主只提供容器与标题栏。
     */

    /** 插件是否声明了整页界面方法(onCreatePage / buildPage 任一)。 */
    fun pluginHasPage(id: String): Boolean {
        val loaded = plugins[id] ?: return false
        return declaresAny(loaded, "onCreatePage", listOf(emptyArray<Class<*>>())) ||
            declaresAny(
                loaded, "buildPage",
                listOf(
                    arrayOf<Class<*>>(android.view.ViewGroup::class.java),
                    arrayOf<Class<*>>(Any::class.java)
                )
            )
    }

    /**
     * 请插件构建整页界面并嵌入 [container]:成功返回要展示的 View
     * (onCreatePage 的返回值 / buildPage 的返回值 / 被插件填充的
     * container 本身),失败/未声明/返回空时返回 null,调用方回退
     * openSettings 路径。
     */
    fun createPluginPage(id: String, container: android.view.ViewGroup): android.view.View? {
        val loaded = plugins[id] ?: run {
            Logger.i("PluginHost: createPluginPage $id 插件未加载")
            return null
        }
        val created = invokeCallbackWithResult(
            loaded, "onCreatePage", emptyArray(), emptyArray()
        )
        Logger.i(
            "PluginHost: createPluginPage $id onCreatePage 返回 " +
                (created?.javaClass?.name ?: "null")
        )
        if (created is android.view.View) return created
        // buildPage 只许调一次:先探测它声明的是哪种签名再 invoke,
        // 两种签名都试一遍会在 void 形态下把页面建两遍(子视图翻倍)。
        val pageSignatures = listOf(
            arrayOf<Class<*>>(android.view.ViewGroup::class.java),
            arrayOf<Class<*>>(Any::class.java)
        )
        val sig = pageSignatures.firstOrNull {
            declaresAny(loaded, "buildPage", listOf(it))
        } ?: return if (container.childCount > 0) container else null
        val built = invokeCallbackWithResult(loaded, "buildPage", arrayOf(container), sig)
        if (built is android.view.View) return built
        return if (container.childCount > 0) container else null
    }

    // ---- 菜单回调分发(第五批 UI 家族) ----
    /*
     * 生态菜单语义:菜单构建时宿主逐插件分发 onCreate* 回调,插件在回调内
     * 同步调 add*MenuItem 登记菜单项(仅登记,不做业务);宿主把收集到的
     * 菜单项注入微信真实菜单(WeChatUiHooks),点击时才回调登记的 action。
     *
     * 收集机制:分发前给该插件的 bridge 挂一个 MenuCollectSession,
     * ApiBridge.add*MenuItem 只在会话存在且种类对上时把菜单项写进
     * 会话(空标题忽略、同插件同次构建同名只留第一项,均按 生态文档);
     * 分发结束立即摘除会话,回调外调用 add* 一律忽略并打日志。
     * onCreate* 走 dispatchLock(invokeCallback),与消息分发同锁模型;
     * 构建发生在用户长按触发的 UI 线程,回调按 生态约定只做登记,轻量。
     */

    /** 分发 onCreateChatItemMenu,收集全部插件登记的聊天菜单项。 */
    fun collectChatMenuItems(bean: MsgInfoBean): List<CollectedMenuItem> =
        collectMenuItems(MENU_KIND_CHAT) { loaded ->
            invokeCallback(
                loaded, "onCreateChatItemMenu",
                arrayOf(bean), arrayOf<Class<*>>(Any::class.java)
            )
        }

    /** 分发 onCreateHomePopMenu,收集全部插件登记的主页菜单项。 */
    fun collectHomeMenuItems(): List<CollectedMenuItem> =
        collectMenuItems(MENU_KIND_HOME) { loaded ->
            invokeCallback(
                loaded, "onCreateHomePopMenu",
                emptyArray(), emptyArray()
            )
        }

    /** 分发 onCreateConversationItemMenu,收集全部插件登记的会话菜单项。 */
    fun collectConversationMenuItems(bean: ConversationBean): List<CollectedMenuItem> =
        collectMenuItems(MENU_KIND_CONVERSATION) { loaded ->
            invokeCallback(
                loaded, "onCreateConversationItemMenu",
                arrayOf(bean), arrayOf<Class<*>>(Any::class.java)
            )
        }

    private fun collectMenuItems(
        kind: Int,
        fire: (LoadedPlugin) -> Unit
    ): List<CollectedMenuItem> {
        if (plugins.isEmpty()) return emptyList()
        val out = ArrayList<CollectedMenuItem>()
        plugins.values.forEach { loaded ->
            val session = MenuCollectSession(kind)
            loaded.bridge.menuSession = session
            try {
                fire(loaded)
            } finally {
                loaded.bridge.menuSession = null
            }
            out.addAll(session.items)
        }
        return out
    }

    /**
     * 菜单项点击回调:在插件的 dispatchLock 内执行登记的 action。
     * [arg] 非空 = 带参形态(聊天菜单传 MsgInfoBean、会话菜单传
     * ConversationBean,经 ScriptAdapters 归一成 Consumer 调用);
     * [arg] 为空 = 主页菜单的无参形态(action 应为 Runnable;
     * 退化形态再试 Consumer.accept(null) 与 bsh 脚本对象的
     * getInterface(Runnable))。
     */
    fun dispatchMenuClick(pluginId: String, action: Any?, arg: Any?) {
        val loaded = plugins[pluginId] ?: run {
            Logger.w("PluginHost: 菜单点击时插件 $pluginId 已不在,忽略")
            return
        }
        synchronized(loaded.dispatchLock) {
            runCatching {
                if (arg != null) {
                    val consumer = ScriptAdapters.asConsumer(action)
                    if (consumer != null) {
                        consumer.accept(arg)
                    } else {
                        Logger.w("PluginHost: 插件 $pluginId 的菜单 action 无法适配为 Consumer: ${action?.javaClass?.name}")
                    }
                } else {
                    runHomeMenuAction(pluginId, action)
                }
            }.onFailure { Logger.e("PluginHost: 插件 $pluginId 菜单点击回调执行失败", it) }
        }
    }

    /**
     * 无参回调分发(第六批 showDialog 的确定/取消动作用):在插件的
     * dispatchLock 内执行 [action],形态与主页菜单点击同路
     * (Runnable 优先,退化 Consumer.accept(null))。
     */
    fun dispatchCallbackAction(pluginId: String, action: Any?, what: String) {
        val loaded = plugins[pluginId] ?: run {
            Logger.w("PluginHost: $what 回调时插件 $pluginId 已不在,忽略")
            return
        }
        synchronized(loaded.dispatchLock) {
            runCatching { runHomeMenuAction(pluginId, action) }
                .onFailure { Logger.e("PluginHost: 插件 $pluginId $what 回调执行失败", it) }
        }
    }

    /**
     * 带参回调分发(第六批确认框/输入框回调用):在插件的 dispatchLock
     * 内把 [action] 归一为 Consumer 后 accept([arg]);[arg] 可为 null
     * (输入框取消时回传 null),与无参形态严格区分,不走 Runnable 退化。
     */
    fun dispatchConsumerCallback(pluginId: String, action: Any?, arg: Any?, what: String) {
        val loaded = plugins[pluginId] ?: run {
            Logger.w("PluginHost: $what 回调时插件 $pluginId 已不在,忽略")
            return
        }
        synchronized(loaded.dispatchLock) {
            runCatching {
                val consumer = ScriptAdapters.asConsumer(action)
                if (consumer != null) {
                    consumer.accept(arg)
                } else {
                    Logger.w("PluginHost: 插件 $pluginId 的 $what 回调无法适配为 Consumer: ${action?.javaClass?.name}")
                }
            }.onFailure { Logger.e("PluginHost: 插件 $pluginId $what 回调执行失败", it) }
        }
    }

    private fun runHomeMenuAction(pluginId: String, action: Any?) {
        when {
            action == null ->
                Logger.w("PluginHost: 插件 $pluginId 的主页菜单 action 为空")
            action is Runnable -> action.run()
            else -> {
                // bsh 脚本对象:反射其 getInterface(Runnable) 拿 Proxy 实现
                // (同 ScriptAdapters 对脚本对象的适配路数)
                val asRunnable = runCatching {
                    val m = action.javaClass.getMethod("getInterface", Class::class.java)
                    m.invoke(action, Runnable::class.java) as? Runnable
                }.getOrNull()
                if (asRunnable != null) {
                    asRunnable.run()
                    return
                }
                val consumer = ScriptAdapters.asConsumer(action)
                if (consumer != null) {
                    consumer.accept(null)
                } else {
                    Logger.w("PluginHost: 插件 $pluginId 的主页菜单 action 无法适配为 Runnable: ${action.javaClass.name}")
                }
            }
        }
    }

    /** 联系人显示名(尽力而为:查 rcontact 昵称,失败回退 wxid 本身)。 */
    private fun displayName(wxid: String): String {
        return runCatching {
            val cursor = DbCapture.rawQuery(
                "SELECT nickname FROM rcontact WHERE username = ?", arrayOf(wxid)
            ) ?: return wxid
            cursor.use { c ->
                if (c.moveToFirst()) c.getString(0) ?: wxid else wxid
            }
        }.getOrDefault(wxid)
    }

    // ---- 回调调用底层 ----

    private fun invokeCallback(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Boolean {
        return invokeCallbackInternal(loaded, name, args, types) != NOT_FOUND
    }

    private fun invokeCallbackWithResult(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        val r = invokeCallbackInternal(loaded, name, args, types)
        return if (r === NOT_FOUND) null else r
    }

    private val NOT_FOUND = Any()

    /** 方法存在但执行抛异常(三态区分用,见 rawInvokeCallbackFull)。 */
    private val THREW = Any()

    /*
     * 回调锁模型(v11 修订,真机 ANR 实证驱动):
     *
     * - 生命周期(onLoad/onUnload)只在专用单线程 WeBox-PluginLoader 上
     *   执行,加载/卸载/重载天然串行,生命周期之间不需要锁;
     * - onLoad 在插件注册进 plugins 表**之前**执行(exec 顺序见
     *   doLoadPlugin),此时分发线程看不见这个插件,onLoad 不持任何锁——
     *   它里面就算做同步重活(查库/发送),也只堵加载线程自己;
     * - 事件分发(onHandleMsg/onClickSendBtn/onMemberChange/onNewFriend)
     *   与 openSettings 共用 per-plugin 的 dispatchLock 串行(解释器非
     *   线程安全);分发回调本身仍在触发线程同步执行——防撤回靠
     *   onHandleMsg 同步改消息内容,这条语义不能动;
     * - onUnload 先从 plugins 表摘除(不再有新分发),再拿 dispatchLock
     *   等在途分发排空后执行,保证不与分发并发触碰解释器。
     *
     * 旧模型是 onLoad 与分发共用一把插件锁:onLoad 里同步调 sendText
     * (构造 NetScene 时同步写库)卡在连接池上时,等同一把锁的消息分发
     * 线程被一起拖死(v10 ANR)。发送 API 已同步改为异步提交(见
     * WeChatSender.sendExecutor),锁拆分是第二道保险:加载期代码无论
     * 做什么,都不再占用分发要等的锁。
     */

    /** 不加锁的回调调用本体:调用方负责保证该解释器不会被并发触碰。 */
    private fun rawInvokeCallback(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        val r = rawInvokeCallbackFull(loaded, name, args, types)
        return if (r === THREW) NOT_FOUND else r
    }

    /**
     * 三态版:方法不存在返 NOT_FOUND、执行抛异常返 THREW、成功返结果。
     * rawInvokeCallback 把 THREW 并回 NOT_FOUND,是给既有消费方的兼容
     * 口径;但签名回退链(先带参、后无参)必须能区分这两者——否则带参
     * 版一抛异常就被误判"未命中",无参版会被连带再执行一遍,副作用
     * 跑两遍。回退链走 invokePluginMethodStrict / 本函数的直用点。
     */
    private fun rawInvokeCallbackFull(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        return runCatching {
            val method = loaded.interpreter.nameSpace.getMethod(name, types)
                ?: return NOT_FOUND
            method.invoke(args, loaded.interpreter)
        }.getOrElse {
            Logger.e("PluginHost: 插件 ${loaded.entry.id} 回调 $name 执行失败", it)
            THREW
        }
    }

    /** 事件分发/openSettings 的回调调用:dispatchLock 串行。 */
    private fun invokeCallbackInternal(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Any? {
        return synchronized(loaded.dispatchLock) {
            rawInvokeCallback(loaded, name, args, types)
        }
    }

    /**
     * 生命周期回调(onLoad):在加载线程上执行,且插件尚未注册进 plugins
     * 表,分发不可能与之并发,故不走 dispatchLock(见上方锁模型)。
     */
    private fun invokeLifecycleCallback(
        loaded: LoadedPlugin,
        name: String,
        args: Array<Any?>,
        types: Array<Class<*>>
    ): Boolean {
        return rawInvokeCallback(loaded, name, args, types) != NOT_FOUND
    }

    /**
     * 生态全局 API 的 prelude:在每个插件解释器里先于 main.java 执行,
     * 把 生态文档中的全局函数定义为对桥对象 __webox 的转发。
     * 只用原版 BeanShell 支持的语法(无 lambda / 无字符串插值)。
     */
    private val PRELUDE = """
        log(m) { __webox.log(m); }
        toast(t) { __webox.toast(t); }
        notify(a, b) { __webox.notify(a, b); }
        delay(ms, r) { __webox.delay(ms, r); }
        eval(code) { return __webox.eval(code); }
        loadJava(p) { __webox.loadJava(p); }
        loadJar(p) { __webox.loadJar(p); }
        loadDex(p) { __webox.loadDex(p); }
        reloadPlugin() { return __webox.reloadPlugin(); }
        getTopActivity() { return __webox.getTopActivity(); }
        setClick(v, m) { v.setOnClickListener(__webox.clickListener(m)); }
        getString(k, d) { return __webox.getString(k, d); }
        putString(k, v) { __webox.putString(k, v); }
        getStringSet(k, d) { return __webox.getStringSet(k, d); }
        putStringSet(k, v) { __webox.putStringSet(k, v); }
        getBoolean(k, d) { return __webox.getBoolean(k, d); }
        putBoolean(k, v) { __webox.putBoolean(k, v); }
        getInt(k, d) { return __webox.getInt(k, d); }
        putInt(k, v) { __webox.putInt(k, v); }
        getFloat(k, d) { return __webox.getFloat(k, d); }
        putFloat(k, v) { __webox.putFloat(k, v); }
        getLong(k, d) { return __webox.getLong(k, d); }
        putLong(k, v) { __webox.putLong(k, v); }
        sendText(t, c) { return __webox.sendText(t, c); }
        sendImage(t, p) { return __webox.sendImage(t, p); }
        sendImage(t, p, x) {
            if (x instanceof Number) { return __webox.sendImage(t, p, x.longValue()); }
            return __webox.sendImageWithAppId(t, p, String.valueOf(x));
        }
        sendVideo(t, p) { return __webox.sendVideo(t, p); }
        sendQuoteMsg(t, c, m) { return __webox.sendQuoteMsg(t, c, m); }
        revokeMsg(m) { return __webox.revokeMsg(m); }
        insertSystemMsg(t, c, tm) { return __webox.insertSystemMsg(t, c, tm); }
        getFriendList() { return __webox.getFriendList(); }
        getGroupList() { return __webox.getGroupList(); }
        getGroupMemberList(g) { return __webox.getGroupMemberList(g); }
        getDisplayName(w) { return __webox.getDisplayName(w); }
        getDisplayName(w, r) { return __webox.getDisplayName(w, r); }
        getFriendName(w) { return __webox.getFriendName(w); }
        getFriendName(w, r) { return __webox.getFriendName(w, r); }
        getFriendDisplayName(w) { return __webox.getFriendDisplayName(w); }
        getFriendDisplayName(w, r) { return __webox.getFriendDisplayName(w, r); }
        getFriendNickName(w) { return __webox.getFriendNickName(w); }
        getFriendRemarkName(w) { return __webox.getFriendRemarkName(w); }
        getGroupMemberCount(g) { return __webox.getGroupMemberCount(g); }
        getAvatarUrl(u) { return __webox.getAvatarUrl(u); }
        getAvatarUrl(u, b) { return __webox.getAvatarUrl(u, b); }
        getOfficialList() { return __webox.getOfficialList(); }
        getContactLabelList() { return __webox.getContactLabelList(); }
        getContactByLabelId(i) { return __webox.getContactByLabelId(i); }
        getContactByLabelName(n) { return __webox.getContactByLabelName(n); }
        getImgFlagRaw(u) { return __webox.getImgFlagRaw(u); }
        queryHistoryMsg(t, st, asc, c) { return __webox.queryHistoryMsg(t, st, asc, c); }
        verifyUser(w, tk, s) { __webox.verifyUser(w, tk, s); }
        verifyUser(w, tk, s, p) { __webox.verifyUser(w, tk, s, p); }
        addChatroomMember(r, m) { if (m instanceof java.util.List) { __webox.addChatroomMemberList(r, m, null); } else { __webox.addChatroomMemberOne(r, String.valueOf(m), null); } }
        addChatroomMember(r, m, reason) { if (m instanceof java.util.List) { __webox.addChatroomMemberList(r, m, reason); } else { __webox.addChatroomMemberOne(r, String.valueOf(m), reason); } }
        inviteChatroomMember(r, m) { if (m instanceof java.util.List) { __webox.inviteChatroomMemberList(r, m, null); } else { __webox.inviteChatroomMemberOne(r, String.valueOf(m), null); } }
        inviteChatroomMember(r, m, reason) { if (m instanceof java.util.List) { __webox.inviteChatroomMemberList(r, m, reason); } else { __webox.inviteChatroomMemberOne(r, String.valueOf(m), reason); } }
        delChatroomMember(r, m) { if (m instanceof java.util.List) { __webox.delChatroomMemberList(r, m); } else { __webox.delChatroomMemberOne(r, String.valueOf(m)); } }
        modifyContactLabelList(u, l) { if (l instanceof java.util.List) { __webox.modifyContactLabelListNames(u, l); } else { __webox.modifyContactLabelList(u, String.valueOf(l)); } }
        get(u, h, cb) { __webox.httpGet(u, h, cb); }
        get(u, h, t, cb) { __webox.httpGet(u, h, t, cb); }
        post(u, p, h, cb) { __webox.httpPost(u, p, h, cb); }
        post(u, p, h, t, cb) { __webox.httpPost(u, p, h, t, cb); }
        getDuration(p) { return __webox.getDuration(p); }
        mp3ToSilk(a, b) { return __webox.mp3ToSilk(a, b); }
        mp3ToSilk(a, b, hz) { return __webox.mp3ToSilk(a, b, hz); }
        silkToMp3(a, b) { return __webox.silkToMp3(a, b); }
        silkToMp3(a, b, hz) { return __webox.silkToMp3(a, b, hz); }
        uploadDeviceStep(s) { __webox.uploadDeviceStep(s); }
        downloadImg(a, b, c, d) { __webox.downloadImg(a, b, c, d); }
        downloadImg(img, p) { __webox.downloadImgBean(img, p); }
        sendEmoji(t, p) { return __webox.sendEmoji(t, p); }
        sendEmoji(t, p, m) { return __webox.sendEmoji(t, p, m.longValue()); }
        sendVoice(t, p) { return __webox.sendVoice(t, p); }
        sendVoice(t, p, d) { return __webox.sendVoice(t, p, d.intValue()); }
        sendLocation(t, j) { return __webox.sendLocationJson(t, j); }
        sendLocation(t, a, b, c, d, e) { return __webox.sendLocation(t, a, b, c, d, e); }
        sendShareCard(t, w) { return __webox.sendShareCard(t, w); }
        sendPat(t, w) { return __webox.sendPat(t, w); }
        sendMediaMsg(t, m, a) { return __webox.sendMediaMsg(t, m, a); }
        shareFile(t, ti, p, a) { return __webox.shareFile(t, ti, p, a); }
        shareWebpage(t, ti, d, u, th, a) { return __webox.shareWebpage(t, ti, d, u, th, a); }
        shareVideo(t, ti, d, u, th, a) { return __webox.shareVideo(t, ti, d, u, th, a); }
        shareText(t, tx, a) { return __webox.shareText(t, tx, a); }
        shareMusic(t, ti, d, u, du, th, a) { return __webox.shareMusic(t, ti, d, u, du, th, a); }
        shareMusicVideo(t, ti, d, u, du, s, dur, l, th, a) { return __webox.shareMusicVideo(t, ti, d, u, du, s, dur, l, th, a); }
        shareMiniProgram(t, ti, d, un, p, th, a) { return __webox.shareMiniProgram(t, ti, d, un, p, th, a); }
        download(u, p, h, cb) { __webox.download(u, p, h, cb); }
        download(u, p, h, t, cb) { __webox.download(u, p, h, t, cb); }
        getTargetTalker() { return __webox.getTargetTalker(); }
        getLoginWxid() { return __webox.getLoginWxid(); }
        getLoginAlias() { return __webox.getLoginAlias(); }
        findClassList(s) { return __webox.findClassList(s); }
        findMemberList(s) { return __webox.findMemberList(s); }
        hookBefore(m, cb) { return __webox.hookBefore(m, cb); }
        hookAfter(m, cb) { return __webox.hookAfter(m, cb); }
        hookReplace(m, f) { return __webox.hookReplace(m, f); }
        unhook(h) { __webox.unhook(h); }
        firstMethod(o, n) { return __webox.firstMethod(o, n); }
        firstMethod(o, n, pc) { return __webox.firstMethod(o, n, pc); }
        firstConstructor(o, pc) { return __webox.firstConstructor(o, pc); }
        firstField(o, n) { return __webox.firstField(o, n); }
        invokeMethod(o, n) { return __webox.invokeMethod(o, n); }
        invokeMethod(o, n, a) {
            if (a instanceof Number) { return __webox.invokeMethod(o, n, a.intValue()); }
            return __webox.invokeMethod(o, n, a);
        }
        invokeMethod(o, n, pc, ps) { return __webox.invokeMethod(o, n, pc, ps); }
        createInstance(o, pc) { return __webox.createInstance(o, pc); }
        createInstance(o, pc, ps) { return __webox.createInstance(o, pc, ps); }
        getField(o, n) { return __webox.getField(o, n); }
        setField(o, n, v) { __webox.setField(o, n, v); }
        // 第四批:朋友圈 / appmsg XML 变体 / sendText 回调形态 / 快照(桩) /
        // 菜单(第五批已转正,见 collectMenuItems) / NetScene 直送。
        // uploadText 单参按 JSONObject 分流
        // (bsh 函数只按参数个数重载,与 sendImage 三参同款处理);
        // evalSnapshot 按 String / InputStream 分流。
        sendText(t, c, cb) { return __webox.sendTextCb(t, c, cb); }
        sendXmlMsg(t, x) { return __webox.sendXmlMsg(t, x); }
        sendCipherMsg(t, ti, c) { return __webox.sendCipherMsg(t, ti, c); }
        sendNoteMsg(t, c) { return __webox.sendNoteMsg(t, c); }
        sendAppBrandMsg(t, ti, p, g) { return __webox.sendAppBrandMsg(t, ti, p, g); }
        uploadText(x) {
            if (x instanceof org.json.JSONObject) { return __webox.uploadTextJson(x); }
            return __webox.uploadText(x);
        }
        uploadText(c, s, n) { return __webox.uploadText(c, s, n); }
        uploadTextAndPicList(j) { return __webox.uploadTextAndPicListJson(j); }
        uploadTextAndPicList(c, p) { return __webox.uploadTextAndPicList(c, p, null, null); }
        uploadTextAndPicList(c, p, s, n) { return __webox.uploadTextAndPicList(c, p, s, n); }
        compileSnapshot(p) { __webox.compileSnapshot(p); }
        evalSnapshot(p) {
            if (p instanceof java.io.InputStream) { __webox.evalSnapshotStream(p); }
            else { __webox.evalSnapshot(p); }
        }
        addChatItemMenuItem(t, i, a) { __webox.addChatItemMenuItem(t, i, a); }
        addHomePopMenuItem(t, i, a) { __webox.addHomePopMenuItem(t, i, a); }
        addConversationItemMenuItem(t, a) { __webox.addConversationItemMenuItem(t, a); }
        sendNetScene(s) { __webox.sendNetScene(s); }
        addToQueue(s) { __webox.sendNetScene(s); }
        // 第五批:UI 辅助(输入框读写;当前会话的 生态名是 getTargetTalker,
        // getCurrentTalker 为同义别名)
        getInputText() { return __webox.getInputText(); }
        setInputText(t) { return __webox.setInputText(t); }
        getCurrentTalker() { return __webox.getCurrentTalker(); }
        // 第六批:UI 家族扩容 —— 页面打开(微信内部显式组件,类名/extra
        // 移植 WeKit WeApi 与 FAB 预设)/ 当前界面查询 / 对话框(回调经
        // PluginHost 分发)/ 会话 UI 状态(置顶/免打扰/清未读/未读数;
        // getUnreadCount/getTotalUnreadCount/getChatInfo 为宿主自创)
        openChat(t) { return __webox.openChat(t); }
        openContactInfo(w) { return __webox.openContactInfo(w); }
        openContactSettings(w) { return __webox.openContactSettings(w); }
        openUserMoments(w) { return __webox.openUserMoments(w); }
        openMoments() { return __webox.openMoments(); }
        openScan() { return __webox.openScan(); }
        openWeChatSettings() { return __webox.openWeChatSettings(); }
        openFavorites() { return __webox.openFavorites(); }
        openFinder() { return __webox.openFinder(); }
        openAddFriends() { return __webox.openAddFriends(); }
        openActivity(c) { return __webox.openActivity(c, null); }
        openActivity(c, e) { return __webox.openActivity(c, e); }
        getCurrentActivity() { return __webox.getCurrentActivityName(); }
        isInChat() { return __webox.isInChat(); }
        getCurrentPage() { return __webox.getCurrentPage(); }
        isForeground() { return __webox.isForeground(); }
        showDialog(t, c, ok, cancel) { return __webox.showDialog(t, c, ok, cancel); }
        showConfirmDialog(t, c, cb) { return __webox.showConfirmDialog(t, c, cb); }
        showInputDialog(t, h, cb) { return __webox.showInputDialog(t, h, cb); }
        setConversationTop(t, top) { return __webox.setConversationTop(t, top); }
        isConversationTop(t) { return __webox.isConversationTop(t); }
        setConversationDnd(t, d) { return __webox.setConversationDnd(t, d); }
        isConversationDnd(t) { return __webox.isConversationDnd(t); }
        markConversationRead(t) { return __webox.markConversationRead(t); }
        markAllConversationsRead() { return __webox.markAllConversationsRead(); }
        getUnreadCount(t) { return __webox.getUnreadCount(t); }
        getTotalUnreadCount() { return __webox.getTotalUnreadCount(); }
        getChatInfo(t) { return __webox.getChatInfo(t); }
        // 第七批:聊天界面家族补项 —— 群信息页 / 发朋友圈编辑页 /
        // 当前聊天信息打包 / 键盘弹收(onBindChatItem 为回调,无转发)
        openChatroomInfo(t) { return __webox.openChatroomInfo(t); }
        openSnsPost() { return __webox.openSnsPost(); }
        getCurrentChatInfo() { return __webox.getCurrentChatInfo(); }
        showKeyboard() { return __webox.showKeyboard(); }
        hideKeyboard() { return __webox.hideKeyboard(); }
        // 第八批:批发扩容 —— 会话列表 / 聊天界面 / 个人 / 通讯录 /
        // 发现 / 系统工具 / 朋友圈消息 / 红包(onRecvRedPacket 为回调,
        // 无转发)。switchToTab 按参数类型分流(数字走序号、字符串走名)。
        getConversationList() { return __webox.getConversationList(); }
        getTopConversations() { return __webox.getTopConversations(); }
        searchConversation(k) { return __webox.searchConversation(k); }
        deleteConversation(t) { return __webox.deleteConversation(t); }
        switchToTab(x) {
            s = String.valueOf(x);
            if (s.matches("-?[0-9]+")) { return __webox.switchToTabIndex(Integer.parseInt(s)); }
            return __webox.switchToTab(s);
        }
        clickSendButton() { return __webox.clickSendButton(); }
        sendInputContent() { return __webox.sendInputContent(); }
        getChatTitle() { return __webox.getChatTitle(); }
        openAddressBook() { return __webox.openAddressBook(); }
        getSelfInfo() { return __webox.getSelfInfo(); }
        openSelfInfo() { return __webox.openSelfInfo(); }
        openMyQrCode() { return __webox.openMyQrCode(); }
        openShopping() { return __webox.openShopping(); }
        openMomentsMsg() { return __webox.openMomentsMsg(); }
        searchContact(k) { return __webox.searchContact(k); }
        getFriendInfo(w) { return __webox.getFriendInfo(w); }
        getContactCount() { return __webox.getContactCount(); }
        getBlackList() { return __webox.getBlackList(); }
        getNewFriendList() { return __webox.getNewFriendList(); }
        getMessageById(m) { return __webox.getMessageById(Long.parseLong(String.valueOf(m))); }
        getMessageBySvrId(m) { return __webox.getMessageBySvrId(Long.parseLong(String.valueOf(m))); }
        getRedPacketInfo(m) { return __webox.getRedPacketInfo(Long.parseLong(String.valueOf(m))); }
        openRedPacket(m) { return __webox.openRedPacket(Long.parseLong(String.valueOf(m))); }
        showToast(t) { return __webox.showToast(t); }
        getClipboardText() { return __webox.getClipboardText(); }
        setClipboardText(t) { return __webox.setClipboardText(t); }
        vibrate(ms) { return __webox.vibrate(Long.parseLong(String.valueOf(ms))); }
        saveImageToGallery(p) { return __webox.saveImageToGallery(p); }
        getDeviceModel() { return __webox.getDeviceModel(); }
        getAndroidVersion() { return __webox.getAndroidVersion(); }
        getWeChatVersionName() { return __webox.getWeChatVersionName(); }
        openUrl(u) { return __webox.openUrl(u); }
        // 第九批:系统/设备扩展 / 联系人全字段 / 群详情 / 朋友圈本地
        // 查询(SnsInfo 独立库,连接靠 DbCapture 写事件截获)/ 插件
        // 目录文件(限自己目录内,宿主做越界校验)
        getBatteryLevel() { return __webox.getBatteryLevel(); }
        isCharging() { return __webox.isCharging(); }
        getNetworkType() { return __webox.getNetworkType(); }
        isScreenOn() { return __webox.isScreenOn(); }
        restartWeChat() { return __webox.restartWeChat(); }
        openAppDetailSettings() { return __webox.openAppDetailSettings(); }
        getContactInfo(w) { return __webox.getContactInfo(w); }
        getChatroomInfo(g) { return __webox.getChatroomInfo(g); }
        getSnsList(n) { return __webox.getSnsList(n.intValue()); }
        getSnsById(m) { return __webox.getSnsById(Long.parseLong(String.valueOf(m))); }
        openMyPage() { return __webox.openMyPage(); }
        getPluginDir() { return __webox.getPluginDir(); }
        readPluginFile(n) { return __webox.readPluginFile(n); }
        writePluginFile(n, t) { return __webox.writePluginFile(n, t); }
        isNightMode() { return __webox.isNightMode(); }
        // 第十批:开放 SQL(只读逃生舱)/ 联系人扩展 / 消息只读查询 /
        // 朋友圈扩展 / 会话状态 / 系统进程扩展 / Intent 逃生舱 /
        // 纯工具箱 / 宿主协作(共享 KV、广播、跨插件调用)。
        // 新回调(无转发,插件按需定义):onPluginBroadcast(fromId,
        // action, data) / onClipboardChange(text) / onScreenOn() /
        // onScreenOff() / onNetworkChange(type) /
        // onBatteryChange(level, isCharging)。
        querySql(s) { return __webox.querySql(s); }
        querySql(s, a) { return __webox.querySql(s, a); }
        querySnsSql(s) { return __webox.querySnsSql(s); }
        querySnsSql(s, a) { return __webox.querySnsSql(s, a); }
        contactExists(w) { return __webox.contactExists(w); }
        getContactType(w) { return __webox.getContactType(w); }
        isFriend(w) { return __webox.isFriend(w); }
        isBlacklisted(w) { return __webox.isBlacklisted(w); }
        getAlias(w) { return __webox.getAlias(w); }
        getWxidByAlias(a) { return __webox.getWxidByAlias(a); }
        getWxidByNickname(n) { return __webox.getWxidByNickname(n); }
        getContactLabelNames(w) { return __webox.getContactLabelNames(w); }
        getLabelMemberCount(i) { return __webox.getLabelMemberCount(i); }
        getGroupCount() { return __webox.getGroupCount(); }
        getOfficialCount() { return __webox.getOfficialCount(); }
        getGroupOwner(r) { return __webox.getGroupOwner(r); }
        isGroupOwner(r, w) { return __webox.isGroupOwner(r, w); }
        getGroupsOfMember(w) { return __webox.getGroupsOfMember(w); }
        getCommonGroups(w) { return __webox.getCommonGroups(w); }
        getGroupMemberDisplayNames(r) { return __webox.getGroupMemberDisplayNames(r); }
        searchGroups(k) { return __webox.searchGroups(k); }
        getFriendRequestCount() { return __webox.getFriendRequestCount(); }
        countMessages(t) { return __webox.countMessages(t); }
        countAllMessages() { return __webox.countAllMessages(); }
        countMessagesByType(t, ty) { return __webox.countMessagesByType(t, ty.intValue()); }
        countMessagesToday() { return __webox.countMessagesToday(); }
        searchMessages(k, n) { return __webox.searchMessages(k, n.intValue()); }
        searchMessagesInTalker(t, k, n) { return __webox.searchMessagesInTalker(t, k, n.intValue()); }
        getMessagesByType(t, ty, n) { return __webox.getMessagesByType(t, ty.intValue(), n.intValue()); }
        getMessagesBetween(t, s, e, n) { return __webox.getMessagesBetween(t, s.longValue(), e.longValue(), n.intValue()); }
        getLatestMessage(t) { return __webox.getLatestMessage(t); }
        getMessagesAfter(t, m, n) { return __webox.getMessagesAfter(t, Long.parseLong(String.valueOf(m)), n.intValue()); }
        getImageMessages(t, n) { return __webox.getImageMessages(t, n.intValue()); }
        getVideoMessages(t, n) { return __webox.getVideoMessages(t, n.intValue()); }
        getVoiceMessages(t, n) { return __webox.getVoiceMessages(t, n.intValue()); }
        getSystemMessages(t, n) { return __webox.getSystemMessages(t, n.intValue()); }
        getMsgImgPath(m) { return __webox.getMsgImgPath(Long.parseLong(String.valueOf(m))); }
        getSnsListByUser(u, n) { return __webox.getSnsListByUser(u, n.intValue()); }
        getSnsCount() { return __webox.getSnsCount(); }
        getSnsCountByUser(u) { return __webox.getSnsCountByUser(u); }
        getSnsCommentCount(m) { return __webox.getSnsCommentCount(Long.parseLong(String.valueOf(m))); }
        getSnsComments(m, n) { return __webox.getSnsComments(Long.parseLong(String.valueOf(m)), n.intValue()); }
        getSnsAuthorList(n) { return __webox.getSnsAuthorList(n.intValue()); }
        getSnsSince(s, n) { return __webox.getSnsSince(s.longValue(), n.intValue()); }
        // 第十一批:朋友圈防删除归档 + 媒体解析(宿主 WeChatSnsGuard /
        // WeChatSnsMedia)。新回调(无转发,插件按需定义):
        // onSnsDelete(snsId, snapshot) / onSnsCommentDelete(snsId, snapshot)。
        getDeletedSnsList(n) { return __webox.getDeletedSnsList(n.intValue()); }
        getDeletedSnsById(m) { return __webox.getDeletedSnsById(Long.parseLong(String.valueOf(m))); }
        getDeletedSnsComments(m) { return __webox.getDeletedSnsComments(Long.parseLong(String.valueOf(m))); }
        clearDeletedSns() { return __webox.clearDeletedSns(); }
        getSnsMediaList(m) { return __webox.getSnsMediaList(Long.parseLong(String.valueOf(m))); }
        getSnsDetail(m) { return __webox.getSnsDetail(Long.parseLong(String.valueOf(m))); }
        setSnsArchiveEnabled(b) { __webox.setSnsArchiveEnabled(b); }
        isSnsArchiveEnabled() { return __webox.isSnsArchiveEnabled(); }
        // 第十二批:朋友圈全量缓存(WA 式):流经本地的帖子全部缓存,
        // 删掉的在缓存里带 deleted 标记照样可查
        getCachedSnsList(n) { return __webox.getCachedSnsList(n.intValue()); }
        getCachedSnsById(m) { return __webox.getCachedSnsById(Long.parseLong(String.valueOf(m))); }
        getCachedSnsCount() { return __webox.getCachedSnsCount(); }
        clearSnsCache() { return __webox.clearSnsCache(); }
        getMuteUnreadTotal() { return __webox.getMuteUnreadTotal(); }
        getUnreadConversationCount() { return __webox.getUnreadConversationCount(); }
        getTotalConversationCount() { return __webox.getTotalConversationCount(); }
        getAtMeConversationList() { return __webox.getAtMeConversationList(); }
        getConversationLastTime(t) { return __webox.getConversationLastTime(t); }
        getDndConversationList() { return __webox.getDndConversationList(); }
        getScreenWidthPx() { return __webox.getScreenWidthPx(); }
        getScreenHeightPx() { return __webox.getScreenHeightPx(); }
        getScreenDensity() { return __webox.getScreenDensity(); }
        getScreenDpi() { return __webox.getScreenDpi(); }
        getLocaleLanguage() { return __webox.getLocaleLanguage(); }
        getTimeZoneId() { return __webox.getTimeZoneId(); }
        isPackageInstalled(p) { return __webox.isPackageInstalled(p); }
        getWeChatVersionCode() { return __webox.getWeChatVersionCode(); }
        getTotalMemoryBytes() { return __webox.getTotalMemoryBytes(); }
        getAvailableMemoryBytes() { return __webox.getAvailableMemoryBytes(); }
        getStorageTotalBytes() { return __webox.getStorageTotalBytes(); }
        getStorageFreeBytes() { return __webox.getStorageFreeBytes(); }
        getBatteryTemperature() { return __webox.getBatteryTemperature(); }
        getBatteryVoltage() { return __webox.getBatteryVoltage(); }
        getUptimeMillis() { return __webox.getUptimeMillis(); }
        getProcessName() { return __webox.getProcessName(); }
        isMainProcess() { return __webox.isMainProcess(); }
        getMyPid() { return __webox.getMyPid(); }
        startActivity(c) { return __webox.startActivity(c, null); }
        startActivity(c, e) { return __webox.startActivity(c, e); }
        sendIntent(a) { return __webox.sendIntent(a, null, null); }
        sendIntent(a, d) { return __webox.sendIntent(a, d, null); }
        sendIntent(a, d, e) { return __webox.sendIntent(a, d, e); }
        openScheme(u) { return __webox.openScheme(u); }
        fileMd5(p) { return __webox.fileMd5(p); }
        fileSha1(p) { return __webox.fileSha1(p); }
        fileSha256(p) { return __webox.fileSha256(p); }
        textMd5(t) { return __webox.textMd5(t); }
        textSha1(t) { return __webox.textSha1(t); }
        textSha256(t) { return __webox.textSha256(t); }
        base64Encode(t) { return __webox.base64Encode(t); }
        base64Decode(t) { return __webox.base64Decode(t); }
        base64EncodeFile(p) { return __webox.base64EncodeFile(p); }
        urlEncode(t) { return __webox.urlEncode(t); }
        urlDecode(t) { return __webox.urlDecode(t); }
        zipFiles(l, p) { return __webox.zipFiles(l, p); }
        unzipFile(z, d) { return __webox.unzipFile(z, d); }
        getImageSize(p) { return __webox.getImageSize(p); }
        compressImage(s, d, q) { return __webox.compressImage(s, d, q.intValue()); }
        readTextFile(p) { return __webox.readTextFile(p); }
        writeTextFile(p, t) { return __webox.writeTextFile(p, t); }
        appendTextFile(p, t) { return __webox.appendTextFile(p, t); }
        fileExists(p) { return __webox.fileExists(p); }
        isFile(p) { return __webox.isFile(p); }
        isDirectory(p) { return __webox.isDirectory(p); }
        getFileSize(p) { return __webox.getFileSize(p); }
        getFileLastModified(p) { return __webox.getFileLastModified(p); }
        deleteFile(p) { return __webox.deleteFile(p); }
        listDir(p) { return __webox.listDir(p); }
        copyFile(s, d) { return __webox.copyFile(s, d); }
        moveFile(s, d) { return __webox.moveFile(s, d); }
        createDirs(p) { return __webox.createDirs(p); }
        getFileName(p) { return __webox.getFileName(p); }
        getFileExtension(p) { return __webox.getFileExtension(p); }
        parseJson(t) { return __webox.parseJson(t); }
        toJson(v) { return __webox.toJson(v); }
        formatTime(ms) { return __webox.formatTime(Long.parseLong(String.valueOf(ms))); }
        formatTime(ms, p) { return __webox.formatTime(Long.parseLong(String.valueOf(ms)), p); }
        randomUUID() { return __webox.randomUUID(); }
        getCurrentTimeMillis() { return __webox.getCurrentTimeMillis(); }
        setSharedValue(k, v) { __webox.setSharedValue(k, v); }
        getSharedValue(k) { return __webox.getSharedValue(k); }
        removeSharedValue(k) { return __webox.removeSharedValue(k); }
        getSharedKeys() { return __webox.getSharedKeys(); }
        clearSharedValues() { __webox.clearSharedValues(); }
        broadcastToPlugins(a, d) { __webox.broadcastToPlugins(a, d); }
        callPluginMethod(i, m, a) { return __webox.callPluginMethod(i, m, a); }
        unloadSelf() { return __webox.unloadSelf(); }
        openPluginSettings() { return __webox.openPluginSettings(); }
        getModuleVersion() { return __webox.getModuleVersion(); }
        isChatroom(w) { return __webox.isChatroom(w); }
        isOfficialAccount(w) { return __webox.isOfficialAccount(w); }
        isSelfWxid(w) { return __webox.isSelfWxid(w); }
getApiCount() { return __webox.getApiCount(); }
getApiNames() { return __webox.getApiNames(); }
getApiVersion() { return __webox.getApiVersion(); }
getPluginCount() { return __webox.getPluginCount(); }
getPluginIdList() { return __webox.getPluginIdList(); }
getPluginNameById(id) { return __webox.getPluginNameById(id); }
getPluginVersionById(id) { return __webox.getPluginVersionById(id); }
getPluginAuthorById(id) { return __webox.getPluginAuthorById(id); }
getPluginUpdateTimeById(id) { return __webox.getPluginUpdateTimeById(id); }
isPluginInstalled(id) { return __webox.isPluginInstalled(id); }
isPluginEnabledById(id) { return __webox.isPluginEnabledById(id); }
pluginHasSettingsPanel(id) { return __webox.pluginHasSettingsPanel(id); }
pluginHasPage(id) { return __webox.pluginHasPage(id); }
getCurrentPluginName() { return __webox.getCurrentPluginName(); }
getCurrentPluginVersion() { return __webox.getCurrentPluginVersion(); }
getCurrentPluginAuthor() { return __webox.getCurrentPluginAuthor(); }
getSharedKeysWithPrefix(prefix) { return __webox.getSharedKeysWithPrefix(prefix); }
hasSharedKey(key) { return __webox.hasSharedKey(key); }
getSharedCount() { return __webox.getSharedCount(); }
setSharedMap(map) { return __webox.setSharedMap(map); }
getForegroundActivityClass() { return __webox.getForegroundActivityClass(); }
getForegroundActivitySimpleName() { return __webox.getForegroundActivitySimpleName(); }
getForegroundPackageName() { return __webox.getForegroundPackageName(); }
notifyWithId(id, title, text) { return __webox.notifyWithId(id.intValue(), title, text); }
cancelNotificationById(id) { return __webox.cancelNotificationById(id.intValue()); }
cancelAllNotifications() { return __webox.cancelAllNotifications(); }
hasClipboardText() { return __webox.hasClipboardText(); }
clearClipboardText() { return __webox.clearClipboardText(); }
vibratePattern(pattern, repeat) { return __webox.vibratePattern(pattern, repeat.intValue()); }
cancelVibrate() { return __webox.cancelVibrate(); }
hasVibrator() { return __webox.hasVibrator(); }
showLongToast(text) { return __webox.showLongToast(text); }
getMsgType(msgId) { return __webox.getMsgType(Long.parseLong(String.valueOf(msgId))); }
getMsgTalker(msgId) { return __webox.getMsgTalker(Long.parseLong(String.valueOf(msgId))); }
getMsgSender(msgId) { return __webox.getMsgSender(Long.parseLong(String.valueOf(msgId))); }
getMsgContent(msgId) { return __webox.getMsgContent(Long.parseLong(String.valueOf(msgId))); }
getMsgRawContent(msgId) { return __webox.getMsgRawContent(Long.parseLong(String.valueOf(msgId))); }
getMsgCreateTime(msgId) { return __webox.getMsgCreateTime(Long.parseLong(String.valueOf(msgId))); }
getMsgIsSend(msgId) { return __webox.getMsgIsSend(Long.parseLong(String.valueOf(msgId))); }
getMsgSvrId(msgId) { return __webox.getMsgSvrId(Long.parseLong(String.valueOf(msgId))); }
getMsgSourceById(msgId) { return __webox.getMsgSourceById(Long.parseLong(String.valueOf(msgId))); }
getMsgAtUsers(msgId) { return __webox.getMsgAtUsers(Long.parseLong(String.valueOf(msgId))); }
getMsgIdBySvrId(svrId) { return __webox.getMsgIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTypeBySvrId(svrId) { return __webox.getMsgTypeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTalkerBySvrId(svrId) { return __webox.getMsgTalkerBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgSenderBySvrId(svrId) { return __webox.getMsgSenderBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgContentBySvrId(svrId) { return __webox.getMsgContentBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgCreateTimeBySvrId(svrId) { return __webox.getMsgCreateTimeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgIsSendBySvrId(svrId) { return __webox.getMsgIsSendBySvrId(Long.parseLong(String.valueOf(svrId))); }
isMsgText(msgId) { return __webox.isMsgText(Long.parseLong(String.valueOf(msgId))); }
isMsgImage(msgId) { return __webox.isMsgImage(Long.parseLong(String.valueOf(msgId))); }
isMsgVoice(msgId) { return __webox.isMsgVoice(Long.parseLong(String.valueOf(msgId))); }
isMsgVideo(msgId) { return __webox.isMsgVideo(Long.parseLong(String.valueOf(msgId))); }
isMsgEmoji(msgId) { return __webox.isMsgEmoji(Long.parseLong(String.valueOf(msgId))); }
isMsgApp(msgId) { return __webox.isMsgApp(Long.parseLong(String.valueOf(msgId))); }
isMsgSystem(msgId) { return __webox.isMsgSystem(Long.parseLong(String.valueOf(msgId))); }
isMsgQuote(msgId) { return __webox.isMsgQuote(Long.parseLong(String.valueOf(msgId))); }
isMsgPat(msgId) { return __webox.isMsgPat(Long.parseLong(String.valueOf(msgId))); }
isMsgFile(msgId) { return __webox.isMsgFile(Long.parseLong(String.valueOf(msgId))); }
isMsgRecalled(msgId) { return __webox.isMsgRecalled(Long.parseLong(String.valueOf(msgId))); }
isMsgAtMe(msgId) { return __webox.isMsgAtMe(Long.parseLong(String.valueOf(msgId))); }
isMsgGroupChat(msgId) { return __webox.isMsgGroupChat(Long.parseLong(String.valueOf(msgId))); }
isMsgLink(msgId) { return __webox.isMsgLink(Long.parseLong(String.valueOf(msgId))); }
isMsgTransfer(msgId) { return __webox.isMsgTransfer(Long.parseLong(String.valueOf(msgId))); }
isMsgRedPacket(msgId) { return __webox.isMsgRedPacket(Long.parseLong(String.valueOf(msgId))); }
isMsgLocation(msgId) { return __webox.isMsgLocation(Long.parseLong(String.valueOf(msgId))); }
isMsgShareCard(msgId) { return __webox.isMsgShareCard(Long.parseLong(String.valueOf(msgId))); }
getMsgImageMd5(msgId) { return __webox.getMsgImageMd5(Long.parseLong(String.valueOf(msgId))); }
getMsgImageBigUrl(msgId) { return __webox.getMsgImageBigUrl(Long.parseLong(String.valueOf(msgId))); }
getMsgImageMidUrl(msgId) { return __webox.getMsgImageMidUrl(Long.parseLong(String.valueOf(msgId))); }
getMsgImageThumbUrl(msgId) { return __webox.getMsgImageThumbUrl(Long.parseLong(String.valueOf(msgId))); }
getMsgImageKey(msgId) { return __webox.getMsgImageKey(Long.parseLong(String.valueOf(msgId))); }
getMsgFileTitle(msgId) { return __webox.getMsgFileTitle(Long.parseLong(String.valueOf(msgId))); }
getMsgFileSize(msgId) { return __webox.getMsgFileSize(Long.parseLong(String.valueOf(msgId))); }
getMsgFileExt(msgId) { return __webox.getMsgFileExt(Long.parseLong(String.valueOf(msgId))); }
getMsgFileMd5(msgId) { return __webox.getMsgFileMd5(Long.parseLong(String.valueOf(msgId))); }
getMsgFileUrl(msgId) { return __webox.getMsgFileUrl(Long.parseLong(String.valueOf(msgId))); }
getMsgFileKey(msgId) { return __webox.getMsgFileKey(Long.parseLong(String.valueOf(msgId))); }
getMsgQuoteTitle(msgId) { return __webox.getMsgQuoteTitle(Long.parseLong(String.valueOf(msgId))); }
getMsgQuoteContent(msgId) { return __webox.getMsgQuoteContent(Long.parseLong(String.valueOf(msgId))); }
getMsgQuoteSender(msgId) { return __webox.getMsgQuoteSender(Long.parseLong(String.valueOf(msgId))); }
getMsgQuoteDisplayName(msgId) { return __webox.getMsgQuoteDisplayName(Long.parseLong(String.valueOf(msgId))); }
getMsgQuoteType(msgId) { return __webox.getMsgQuoteType(Long.parseLong(String.valueOf(msgId))); }
getMsgPatFromUser(msgId) { return __webox.getMsgPatFromUser(Long.parseLong(String.valueOf(msgId))); }
getMsgPatTargetUser(msgId) { return __webox.getMsgPatTargetUser(Long.parseLong(String.valueOf(msgId))); }
getMsgPatTemplate(msgId) { return __webox.getMsgPatTemplate(Long.parseLong(String.valueOf(msgId))); }
getMsgPatTime(msgId) { return __webox.getMsgPatTime(Long.parseLong(String.valueOf(msgId))); }
getMsgAppTitle(msgId) { return __webox.getMsgAppTitle(Long.parseLong(String.valueOf(msgId))); }
getMsgAppDesc(msgId) { return __webox.getMsgAppDesc(Long.parseLong(String.valueOf(msgId))); }
getMsgAppUrl(msgId) { return __webox.getMsgAppUrl(Long.parseLong(String.valueOf(msgId))); }
getMsgAppType(msgId) { return __webox.getMsgAppType(Long.parseLong(String.valueOf(msgId))); }
getMsgAppSourceName(msgId) { return __webox.getMsgAppSourceName(Long.parseLong(String.valueOf(msgId))); }
getMsgLocationX(msgId) { return __webox.getMsgLocationX(Long.parseLong(String.valueOf(msgId))); }
getMsgLocationY(msgId) { return __webox.getMsgLocationY(Long.parseLong(String.valueOf(msgId))); }
getMsgLocationLabel(msgId) { return __webox.getMsgLocationLabel(Long.parseLong(String.valueOf(msgId))); }
getMsgLocationPoiName(msgId) { return __webox.getMsgLocationPoiName(Long.parseLong(String.valueOf(msgId))); }
getMsgLocationScale(msgId) { return __webox.getMsgLocationScale(Long.parseLong(String.valueOf(msgId))); }
getMsgVoiceLengthMs(msgId) { return __webox.getMsgVoiceLengthMs(Long.parseLong(String.valueOf(msgId))); }
getMessageMap(msgId) { return __webox.getMessageMap(Long.parseLong(String.valueOf(msgId))); }
getMessageMapBySvrId(svrId) { return __webox.getMessageMapBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgField(msgId, field) { return __webox.getMsgField(Long.parseLong(String.valueOf(msgId)), field); }
countTextMessages(talker) { return __webox.countTextMessages(talker); }
countImageMessages(talker) { return __webox.countImageMessages(talker); }
countVoiceMessages(talker) { return __webox.countVoiceMessages(talker); }
countVideoMessages(talker) { return __webox.countVideoMessages(talker); }
countEmojiMessages(talker) { return __webox.countEmojiMessages(talker); }
countAppMessages(talker) { return __webox.countAppMessages(talker); }
countLocationMessages(talker) { return __webox.countLocationMessages(talker); }
countShareCardMessages(talker) { return __webox.countShareCardMessages(talker); }
countVoipMessages(talker) { return __webox.countVoipMessages(talker); }
countSystemMessages(talker) { return __webox.countSystemMessages(talker); }
countTransferMessages(talker) { return __webox.countTransferMessages(talker); }
countRedPacketMessages(talker) { return __webox.countRedPacketMessages(talker); }
countAllTextMessages() { return __webox.countAllTextMessages(); }
countAllImageMessages() { return __webox.countAllImageMessages(); }
countAllVoiceMessages() { return __webox.countAllVoiceMessages(); }
countAllVideoMessages() { return __webox.countAllVideoMessages(); }
countAllEmojiMessages() { return __webox.countAllEmojiMessages(); }
countAllAppMessages() { return __webox.countAllAppMessages(); }
countAllSystemMessages() { return __webox.countAllSystemMessages(); }
countAllMessagesByType(type) { return __webox.countAllMessagesByType(type.intValue()); }
countGroupMessages() { return __webox.countGroupMessages(); }
countPrivateMessages() { return __webox.countPrivateMessages(); }
countOfficialMessages() { return __webox.countOfficialMessages(); }
countSentMessages() { return __webox.countSentMessages(); }
countReceivedMessages() { return __webox.countReceivedMessages(); }
getTextMessages(talker, limit) { return __webox.getTextMessages(talker, limit.intValue()); }
getEmojiMessages(talker, limit) { return __webox.getEmojiMessages(talker, limit.intValue()); }
getAppMessages(talker, limit) { return __webox.getAppMessages(talker, limit.intValue()); }
getLocationMessages(talker, limit) { return __webox.getLocationMessages(talker, limit.intValue()); }
getShareCardMessages(talker, limit) { return __webox.getShareCardMessages(talker, limit.intValue()); }
getVoipMessages(talker, limit) { return __webox.getVoipMessages(talker, limit.intValue()); }
getAllTextMessages(limit) { return __webox.getAllTextMessages(limit.intValue()); }
getAllImageMessages(limit) { return __webox.getAllImageMessages(limit.intValue()); }
getAllVideoMessages(limit) { return __webox.getAllVideoMessages(limit.intValue()); }
getAllVoiceMessages(limit) { return __webox.getAllVoiceMessages(limit.intValue()); }
getAllAppMessages(limit) { return __webox.getAllAppMessages(limit.intValue()); }
getAllEmojiMessages(limit) { return __webox.getAllEmojiMessages(limit.intValue()); }
getAllSystemMessages(limit) { return __webox.getAllSystemMessages(limit.intValue()); }
getAllMessagesByType(type, limit) { return __webox.getAllMessagesByType(type.intValue(), limit.intValue()); }
getMessagesByTypes(talker, typesCsv, limit) { return __webox.getMessagesByTypes(talker, typesCsv, limit.intValue()); }
countMessagesByTypes(talker, typesCsv) { return __webox.countMessagesByTypes(talker, typesCsv); }
countMessagesBySender(talker, wxid) { return __webox.countMessagesBySender(talker, wxid); }
getMessagesBySender(talker, wxid, limit) { return __webox.getMessagesBySender(talker, wxid, limit.intValue()); }
countMyMessages(talker) { return __webox.countMyMessages(talker); }
countTheirMessages(talker) { return __webox.countTheirMessages(talker); }
getMyMessages(talker, limit) { return __webox.getMyMessages(talker, limit.intValue()); }
getTheirMessages(talker, limit) { return __webox.getTheirMessages(talker, limit.intValue()); }
countMessagesYesterday() { return __webox.countMessagesYesterday(); }
countMessagesYesterdayIn(talker) { return __webox.countMessagesYesterdayIn(talker); }
countMessagesThisWeek() { return __webox.countMessagesThisWeek(); }
countMessagesThisWeekIn(talker) { return __webox.countMessagesThisWeekIn(talker); }
countMessagesThisMonth() { return __webox.countMessagesThisMonth(); }
countMessagesThisMonthIn(talker) { return __webox.countMessagesThisMonthIn(talker); }
countMessagesLastDays(days) { return __webox.countMessagesLastDays(days.intValue()); }
countMessagesLastDaysIn(talker, days) { return __webox.countMessagesLastDaysIn(talker, days.intValue()); }
countMessagesSince(sinceMs) { return __webox.countMessagesSince(Long.parseLong(String.valueOf(sinceMs))); }
countMessagesSinceIn(talker, sinceMs) { return __webox.countMessagesSinceIn(talker, Long.parseLong(String.valueOf(sinceMs))); }
countMessagesBetweenAll(startMs, endMs) { return __webox.countMessagesBetweenAll(Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs))); }
getMessagesTodayList(talker, limit) { return __webox.getMessagesTodayList(talker, limit.intValue()); }
getAllMessagesToday(limit) { return __webox.getAllMessagesToday(limit.intValue()); }
getMessagesYesterdayList(talker, limit) { return __webox.getMessagesYesterdayList(talker, limit.intValue()); }
getAllMessagesYesterday(limit) { return __webox.getAllMessagesYesterday(limit.intValue()); }
getMessagesThisWeekList(talker, limit) { return __webox.getMessagesThisWeekList(talker, limit.intValue()); }
getMessagesThisMonthList(talker, limit) { return __webox.getMessagesThisMonthList(talker, limit.intValue()); }
getAllMessagesSince(sinceMs, limit) { return __webox.getAllMessagesSince(Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
getAllMessagesBetween(startMs, endMs, limit) { return __webox.getAllMessagesBetween(Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs)), limit.intValue()); }
getMessagesBefore(talker, beforeMs, limit) { return __webox.getMessagesBefore(talker, Long.parseLong(String.valueOf(beforeMs)), limit.intValue()); }
getMessagesSinceIn(talker, sinceMs, limit) { return __webox.getMessagesSinceIn(talker, Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
getMessagesOnDate(talker, dateStr, limit) { return __webox.getMessagesOnDate(talker, dateStr, limit.intValue()); }
countMessagesOnDate(talker, dateStr) { return __webox.countMessagesOnDate(talker, dateStr); }
countKeywordMessages(keyword) { return __webox.countKeywordMessages(keyword); }
countKeywordMessagesIn(talker, keyword) { return __webox.countKeywordMessagesIn(talker, keyword); }
searchMessagesSince(keyword, sinceMs, limit) { return __webox.searchMessagesSince(keyword, Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
searchMessagesBetween(keyword, startMs, endMs, limit) { return __webox.searchMessagesBetween(keyword, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs)), limit.intValue()); }
searchMessagesInTalkerBetween(talker, keyword, startMs, endMs, limit) { return __webox.searchMessagesInTalkerBetween(talker, keyword, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs)), limit.intValue()); }
getKeywordTopTalkers(keyword, limit) { return __webox.getKeywordTopTalkers(keyword, limit.intValue()); }
searchMessagesByRegex(talker, regex, limit) { return __webox.searchMessagesByRegex(talker, regex, limit.intValue()); }
getMessagesAround(talker, msgId, before, after) { return __webox.getMessagesAround(talker, Long.parseLong(String.valueOf(msgId)), before.intValue(), after.intValue()); }
getFirstMessage(talker) { return __webox.getFirstMessage(talker); }
getFirstMessageTime(talker) { return __webox.getFirstMessageTime(talker); }
getLastMessageTime(talker) { return __webox.getLastMessageTime(talker); }
getEarliestMessage() { return __webox.getEarliestMessage(); }
getLatestMessageAll() { return __webox.getLatestMessageAll(); }
getRandomMessage(talker) { return __webox.getRandomMessage(talker); }
getLongestMessage(talker) { return __webox.getLongestMessage(talker); }
getMessageCountByDay(talker, days) { return __webox.getMessageCountByDay(talker, days.intValue()); }
getMessageCountByMonth(talker) { return __webox.getMessageCountByMonth(talker); }
getMessageCountByHour(talker) { return __webox.getMessageCountByHour(talker); }
countMessagesByHour(talker, hour) { return __webox.countMessagesByHour(talker, hour.intValue()); }
getMessagesByHour(talker, hour, limit) { return __webox.getMessagesByHour(talker, hour.intValue(), limit.intValue()); }
getBusiestHour(talker) { return __webox.getBusiestHour(talker); }
getTopTalkers(limit) { return __webox.getTopTalkers(limit.intValue()); }
getTopGroupTalkers(limit) { return __webox.getTopGroupTalkers(limit.intValue()); }
getTopPrivateTalkers(limit) { return __webox.getTopPrivateTalkers(limit.intValue()); }
getMostActiveTalker() { return __webox.getMostActiveTalker(); }
getGroupTopSpeakers(roomId, limit) { return __webox.getGroupTopSpeakers(roomId, limit.intValue()); }
getGroupMemberMessageCount(roomId, wxid) { return __webox.getGroupMemberMessageCount(roomId, wxid); }
getGroupActiveMemberCount(roomId, days) { return __webox.getGroupActiveMemberCount(roomId, days.intValue()); }
getGroupSilentMembers(roomId, days, limit) { return __webox.getGroupSilentMembers(roomId, days.intValue(), limit.intValue()); }
getChatSpanDays(talker) { return __webox.getChatSpanDays(talker); }
getAvgMessagesPerDay(talker) { return __webox.getAvgMessagesPerDay(talker); }
exportMessagesText(talker, limit) { return __webox.exportMessagesText(talker, limit.intValue()); }
getContactPyInitial(wxid) { return __webox.getContactPyInitial(wxid); }
getContactQuanPin(wxid) { return __webox.getContactQuanPin(wxid); }
getContactVerifyFlag(wxid) { return __webox.getContactVerifyFlag(wxid); }
getContactLabelIds(wxid) { return __webox.getContactLabelIds(wxid); }
getContactLabelIdList(wxid) { return __webox.getContactLabelIdList(wxid); }
getContactEncryptWxid(wxid) { return __webox.getContactEncryptWxid(wxid); }
getContactAvatarBig(wxid) { return __webox.getContactAvatarBig(wxid); }
getContactField(wxid, field) { return __webox.getContactField(wxid, field); }
isVerifiedAccount(wxid) { return __webox.isVerifiedAccount(wxid); }
getFriendsWithRemark(limit) { return __webox.getFriendsWithRemark(limit.intValue()); }
getFriendsWithoutRemark(limit) { return __webox.getFriendsWithoutRemark(limit.intValue()); }
countFriendsWithRemark() { return __webox.countFriendsWithRemark(); }
countFriendsWithoutRemark() { return __webox.countFriendsWithoutRemark(); }
getFriendsByPyInitial(initial, limit) { return __webox.getFriendsByPyInitial(initial, limit.intValue()); }
getContactsByPyInitial(initial, limit) { return __webox.getContactsByPyInitial(initial, limit.intValue()); }
countLabeledFriends() { return __webox.countLabeledFriends(); }
getVerifiedAccountList(limit) { return __webox.getVerifiedAccountList(limit.intValue()); }
getVerifiedAccountCount() { return __webox.getVerifiedAccountCount(); }
getOpenImContactList(limit) { return __webox.getOpenImContactList(limit.intValue()); }
getOpenImContactCount() { return __webox.getOpenImContactCount(); }
getDeletedContactList(limit) { return __webox.getDeletedContactList(limit.intValue()); }
getDeletedContactCount() { return __webox.getDeletedContactCount(); }
countBlacklisted() { return __webox.countBlacklisted(); }
getImChatroomList() { return __webox.getImChatroomList(); }
getImChatroomCount() { return __webox.getImChatroomCount(); }
getLabelIdByName(name) { return __webox.getLabelIdByName(name); }
getLabelNameById(labelId) { return __webox.getLabelNameById(labelId.intValue()); }
getAllLabelIds() { return __webox.getAllLabelIds(); }
getLabelCount() { return __webox.getLabelCount(); }
getMostUsedLabel() { return __webox.getMostUsedLabel(); }
getFriendRequestList(limit) { return __webox.getFriendRequestList(limit.intValue()); }
getFriendRequestMessages(limit) { return __webox.getFriendRequestMessages(limit.intValue()); }
getGroupNotice(roomId) { return __webox.getGroupNotice(roomId); }
getGroupNoticeEditor(roomId) { return __webox.getGroupNoticeEditor(roomId); }
getGroupNoticeTime(roomId) { return __webox.getGroupNoticeTime(roomId); }
getGroupName(roomId) { return __webox.getGroupName(roomId); }
getGroupOwnerName(roomId) { return __webox.getGroupOwnerName(roomId); }
getGroupAvatarUrl(roomId) { return __webox.getGroupAvatarUrl(roomId); }
getGroupsOwnedBy(wxid) { return __webox.getGroupsOwnedBy(wxid); }
getMyOwnedGroups() { return __webox.getMyOwnedGroups(); }
countGroupsOwnedBy(wxid) { return __webox.countGroupsOwnedBy(wxid); }
getBiggestGroup() { return __webox.getBiggestGroup(); }
getGroupTotalMembers() { return __webox.getGroupTotalMembers(); }
getAverageGroupSize() { return __webox.getAverageGroupSize(); }
isGroupMember(roomId, wxid) { return __webox.isGroupMember(roomId, wxid); }
getGroupMemberIndex(roomId, wxid) { return __webox.getGroupMemberIndex(roomId, wxid); }
getGroupMemberNickname(roomId, wxid) { return __webox.getGroupMemberNickname(roomId, wxid); }
getGroupMemberRemark(roomId, wxid) { return __webox.getGroupMemberRemark(roomId, wxid); }
getGroupMemberAvatarUrl(roomId, wxid) { return __webox.getGroupMemberAvatarUrl(roomId, wxid); }
getGroupMemberInfo(roomId, wxid) { return __webox.getGroupMemberInfo(roomId, wxid); }
getGroupMembersInfo(roomId, limit) { return __webox.getGroupMembersInfo(roomId, limit.intValue()); }
getCommonGroupNames(wxid) { return __webox.getCommonGroupNames(wxid); }
getCommonGroupCount(wxid) { return __webox.getCommonGroupCount(wxid); }
getFriendsByMessageCount(limit) { return __webox.getFriendsByMessageCount(limit.intValue()); }
getSnsLikes(snsId, limit) { return __webox.getSnsLikes(Long.parseLong(String.valueOf(snsId)), limit.intValue()); }
getSnsCommentRows(snsId, limit) { return __webox.getSnsCommentRows(Long.parseLong(String.valueOf(snsId)), limit.intValue()); }
getSnsLikeCount(snsId) { return __webox.getSnsLikeCount(Long.parseLong(String.valueOf(snsId))); }
getSnsRealCommentCount(snsId) { return __webox.getSnsRealCommentCount(Long.parseLong(String.valueOf(snsId))); }
getSnsLikeUsers(snsId) { return __webox.getSnsLikeUsers(Long.parseLong(String.valueOf(snsId))); }
getSnsCommentUsers(snsId) { return __webox.getSnsCommentUsers(Long.parseLong(String.valueOf(snsId))); }
getSnsInteractionUsers(snsId) { return __webox.getSnsInteractionUsers(Long.parseLong(String.valueOf(snsId))); }
getSnsCommentsByUser(snsId, userName) { return __webox.getSnsCommentsByUser(Long.parseLong(String.valueOf(snsId)), userName); }
getSnsLastInteractionTime(snsId) { return __webox.getSnsLastInteractionTime(Long.parseLong(String.valueOf(snsId))); }
isSnsLikedByMe(snsId) { return __webox.isSnsLikedByMe(Long.parseLong(String.valueOf(snsId))); }
getMyLikedSnsIds(limit) { return __webox.getMyLikedSnsIds(limit.intValue()); }
getMyLikedSnsCount() { return __webox.getMyLikedSnsCount(); }
getSnsLikesReceivedCount() { return __webox.getSnsLikesReceivedCount(); }
getSnsCommentsReceivedCount() { return __webox.getSnsCommentsReceivedCount(); }
getSnsInteractionsReceivedCount() { return __webox.getSnsInteractionsReceivedCount(); }
getWhoLikedMe(limit) { return __webox.getWhoLikedMe(limit.intValue()); }
getLikesGivenTo(userName) { return __webox.getLikesGivenTo(userName); }
getSnsUserName(snsId) { return __webox.getSnsUserName(Long.parseLong(String.valueOf(snsId))); }
getSnsCreateTimeSec(snsId) { return __webox.getSnsCreateTimeSec(Long.parseLong(String.valueOf(snsId))); }
getSnsTypeValue(snsId) { return __webox.getSnsTypeValue(Long.parseLong(String.valueOf(snsId))); }
getSnsSourceType(snsId) { return __webox.getSnsSourceType(Long.parseLong(String.valueOf(snsId))); }
getSnsText(snsId) { return __webox.getSnsText(Long.parseLong(String.valueOf(snsId))); }
getSnsContentType(snsId) { return __webox.getSnsContentType(Long.parseLong(String.valueOf(snsId))); }
getSnsTitle(snsId) { return __webox.getSnsTitle(Long.parseLong(String.valueOf(snsId))); }
getSnsDescription(snsId) { return __webox.getSnsDescription(Long.parseLong(String.valueOf(snsId))); }
getSnsMediaCount(snsId) { return __webox.getSnsMediaCount(Long.parseLong(String.valueOf(snsId))); }
getSnsMediaUrls(snsId) { return __webox.getSnsMediaUrls(Long.parseLong(String.valueOf(snsId))); }
getSnsThumbUrls(snsId) { return __webox.getSnsThumbUrls(Long.parseLong(String.valueOf(snsId))); }
getSnsFirstMediaUrl(snsId) { return __webox.getSnsFirstMediaUrl(Long.parseLong(String.valueOf(snsId))); }
getSnsVideoUrl(snsId) { return __webox.getSnsVideoUrl(Long.parseLong(String.valueOf(snsId))); }
getSnsByContentType(contentType, limit) { return __webox.getSnsByContentType(contentType.intValue(), limit.intValue()); }
getSnsImagePosts(limit) { return __webox.getSnsImagePosts(limit.intValue()); }
getSnsVideoPosts(limit) { return __webox.getSnsVideoPosts(limit.intValue()); }
getSnsTextPosts(limit) { return __webox.getSnsTextPosts(limit.intValue()); }
getSnsLinkPosts(limit) { return __webox.getSnsLinkPosts(limit.intValue()); }
searchSnsByKeyword(keyword, limit) { return __webox.searchSnsByKeyword(keyword, limit.intValue()); }
getSnsTotalMediaCount() { return __webox.getSnsTotalMediaCount(); }
getSnsTodayCount() { return __webox.getSnsTodayCount(); }
getSnsTodayList(limit) { return __webox.getSnsTodayList(limit.intValue()); }
getSnsBetween(startSec, endSec, limit) { return __webox.getSnsBetween(Long.parseLong(String.valueOf(startSec)), Long.parseLong(String.valueOf(endSec)), limit.intValue()); }
getSnsBySourceType(sourceType, limit) { return __webox.getSnsBySourceType(sourceType.intValue(), limit.intValue()); }
countSnsBySourceType(sourceType) { return __webox.countSnsBySourceType(sourceType.intValue()); }
getMySnsList(limit) { return __webox.getMySnsList(limit.intValue()); }
getMySnsCount() { return __webox.getMySnsCount(); }
getSnsUserStats(userName) { return __webox.getSnsUserStats(userName); }
getSnsFirstTimeByUser(userName) { return __webox.getSnsFirstTimeByUser(userName); }
getSnsLastTimeByUser(userName) { return __webox.getSnsLastTimeByUser(userName); }
getCachedSnsDeletedCount() { return __webox.getCachedSnsDeletedCount(); }
getCachedSnsByUser(userName, limit) { return __webox.getCachedSnsByUser(userName, limit.intValue()); }
getCachedDeletedSnsByUser(userName, limit) { return __webox.getCachedDeletedSnsByUser(userName, limit.intValue()); }
getCachedSnsCountByUser(userName) { return __webox.getCachedSnsCountByUser(userName); }
getCachedSnsAuthors(limit) { return __webox.getCachedSnsAuthors(limit.intValue()); }
searchCachedSns(keyword, limit) { return __webox.searchCachedSns(keyword, limit.intValue()); }
getCachedSnsMediaTotal() { return __webox.getCachedSnsMediaTotal(); }
isSnsCached(snsId) { return __webox.isSnsCached(Long.parseLong(String.valueOf(snsId))); }
isSnsMarkedDeleted(snsId) { return __webox.isSnsMarkedDeleted(Long.parseLong(String.valueOf(snsId))); }
getCachedSnsText(snsId) { return __webox.getCachedSnsText(Long.parseLong(String.valueOf(snsId))); }
getCachedSnsMediaList(snsId) { return __webox.getCachedSnsMediaList(Long.parseLong(String.valueOf(snsId))); }
getDeletedSnsCommentCount(snsId) { return __webox.getDeletedSnsCommentCount(Long.parseLong(String.valueOf(snsId))); }
getConversationDigest(talker) { return __webox.getConversationDigest(talker); }
getConversationDigestUser(talker) { return __webox.getConversationDigestUser(talker); }
getConversationContent(talker) { return __webox.getConversationContent(talker); }
getConversationMsgType(talker) { return __webox.getConversationMsgType(talker); }
getConversationFlag(talker) { return __webox.getConversationFlag(talker); }
getConversationParentRef(talker) { return __webox.getConversationParentRef(talker); }
getConversationMsgCount(talker) { return __webox.getConversationMsgCount(talker); }
getConversationIsSend(talker) { return __webox.getConversationIsSend(talker); }
getConversationField(talker, field) { return __webox.getConversationField(talker, field); }
getTotalConversationMsgCount() { return __webox.getTotalConversationMsgCount(); }
countGroupConversations() { return __webox.countGroupConversations(); }
countPrivateConversations() { return __webox.countPrivateConversations(); }
countOfficialConversations() { return __webox.countOfficialConversations(); }
countTopConversations() { return __webox.countTopConversations(); }
countDndConversations() { return __webox.countDndConversations(); }
countAtMeConversations() { return __webox.countAtMeConversations(); }
dp2px(v, dp) { return __webox.dp2px(v, dp.doubleValue()); }
px2dp(v, px) { return __webox.px2dp(v, px.intValue()); }
sp2px(v, sp) { return __webox.sp2px(v, sp.doubleValue()); }
px2sp(v, px) { return __webox.px2sp(v, px.intValue()); }
dp2pxGlobal(dp) { return __webox.dp2pxGlobal(dp.doubleValue()); }
px2dpGlobal(px) { return __webox.px2dpGlobal(px.intValue()); }
findViewByIdIn(root, id) { return __webox.findViewByIdIn(root, id.intValue()); }
findViewByClass(root, className) { return __webox.findViewByClass(root, className); }
findViewsByClass(root, className, limit) { return __webox.findViewsByClass(root, className, limit.intValue()); }
findViewByText(root, text) { return __webox.findViewByText(root, text); }
findViewByExactText(root, text) { return __webox.findViewByExactText(root, text); }
findParentByClass(v, className) { return __webox.findParentByClass(v, className); }
getViewClassName(v) { return __webox.getViewClassName(v); }
getViewSimpleClassName(v) { return __webox.getViewSimpleClassName(v); }
getViewId(v) { return __webox.getViewId(v); }
getViewIdName(v) { return __webox.getViewIdName(v); }
setViewIdValue(v, id) { return __webox.setViewIdValue(v, id.intValue()); }
getViewVisibility(v) { return __webox.getViewVisibility(v); }
getViewVisibilityName(v) { return __webox.getViewVisibilityName(v); }
setViewVisibility(v, visibility) { return __webox.setViewVisibility(v, visibility.intValue()); }
setViewVisibilityByName(v, name) { return __webox.setViewVisibilityByName(v, name); }
showView(v) { return __webox.showView(v); }
hideView(v) { return __webox.hideView(v); }
goneView(v) { return __webox.goneView(v); }
isViewVisible(v) { return __webox.isViewVisible(v); }
isViewShown(v) { return __webox.isViewShown(v); }
isViewGone(v) { return __webox.isViewGone(v); }
getViewWidth(v) { return __webox.getViewWidth(v); }
getViewHeight(v) { return __webox.getViewHeight(v); }
getViewMeasuredWidth(v) { return __webox.getViewMeasuredWidth(v); }
getViewMeasuredHeight(v) { return __webox.getViewMeasuredHeight(v); }
measureViewWidth(v) { return __webox.measureViewWidth(v); }
measureViewHeight(v) { return __webox.measureViewHeight(v); }
getViewLeft(v) { return __webox.getViewLeft(v); }
getViewTop(v) { return __webox.getViewTop(v); }
getViewScreenX(v) { return __webox.getViewScreenX(v); }
getViewScreenY(v) { return __webox.getViewScreenY(v); }
getViewCenterScreenX(v) { return __webox.getViewCenterScreenX(v); }
getViewCenterScreenY(v) { return __webox.getViewCenterScreenY(v); }
isViewOnScreen(v) { return __webox.isViewOnScreen(v); }
getViewAlphaValue(v) { return __webox.getViewAlphaValue(v); }
setViewAlphaValue(v, alpha) { return __webox.setViewAlphaValue(v, alpha.doubleValue()); }
setViewEnabledState(v, enabled) { return __webox.setViewEnabledState(v, enabled); }
isViewEnabledState(v) { return __webox.isViewEnabledState(v); }
setViewClickableState(v, clickable) { return __webox.setViewClickableState(v, clickable); }
setViewSelectedState(v, selected) { return __webox.setViewSelectedState(v, selected); }
isViewSelectedState(v) { return __webox.isViewSelectedState(v); }
setViewFocusableState(v, focusable) { return __webox.setViewFocusableState(v, focusable); }
requestViewFocus(v) { return __webox.requestViewFocus(v); }
clearViewFocus(v) { return __webox.clearViewFocus(v); }
isViewFocused(v) { return __webox.isViewFocused(v); }
performViewClick(v) { return __webox.performViewClick(v); }
performViewLongClick(v) { return __webox.performViewLongClick(v); }
bringViewToFront(v) { return __webox.bringViewToFront(v); }
getViewTagValue(v) { return __webox.getViewTagValue(v); }
setViewTagValue(v, tag) { return __webox.setViewTagValue(v, tag); }
getViewContentDescription(v) { return __webox.getViewContentDescription(v); }
setViewContentDescription(v, desc) { return __webox.setViewContentDescription(v, desc); }
setViewElevationPx(v, elevation) { return __webox.setViewElevationPx(v, elevation.doubleValue()); }
getViewRotationValue(v) { return __webox.getViewRotationValue(v); }
setViewRotationValue(v, degrees) { return __webox.setViewRotationValue(v, degrees.doubleValue()); }
setViewScale(v, scaleX, scaleY) { return __webox.setViewScale(v, scaleX.doubleValue(), scaleY.doubleValue()); }
setViewTranslation(v, xPx, yPx) { return __webox.setViewTranslation(v, xPx.doubleValue(), yPx.doubleValue()); }
invalidateView(v) { return __webox.invalidateView(v); }
getViewLayoutWidth(v) { return __webox.getViewLayoutWidth(v); }
getViewLayoutHeight(v) { return __webox.getViewLayoutHeight(v); }
setViewLayoutSize(v, widthPx, heightPx) { return __webox.setViewLayoutSize(v, widthPx.intValue(), heightPx.intValue()); }
setViewLayoutSizeDp(v, widthDp, heightDp) { return __webox.setViewLayoutSizeDp(v, widthDp.doubleValue(), heightDp.doubleValue()); }
getViewMargins(v) { return __webox.getViewMargins(v); }
setViewMargins(v, left, top, right, bottom) { return __webox.setViewMargins(v, left.intValue(), top.intValue(), right.intValue(), bottom.intValue()); }
setViewMarginsDp(v, left, top, right, bottom) { return __webox.setViewMarginsDp(v, left.doubleValue(), top.doubleValue(), right.doubleValue(), bottom.doubleValue()); }
setViewPaddingPx(v, left, top, right, bottom) { return __webox.setViewPaddingPx(v, left.intValue(), top.intValue(), right.intValue(), bottom.intValue()); }
setViewPaddingDp(v, left, top, right, bottom) { return __webox.setViewPaddingDp(v, left.doubleValue(), top.doubleValue(), right.doubleValue(), bottom.doubleValue()); }
getViewPadding(v) { return __webox.getViewPadding(v); }
getViewWeight(v) { return __webox.getViewWeight(v); }
setViewWeight(v, weight) { return __webox.setViewWeight(v, weight.doubleValue()); }
setViewMinSize(v, widthPx, heightPx) { return __webox.setViewMinSize(v, widthPx.intValue(), heightPx.intValue()); }
getChildCountOf(v) { return __webox.getChildCountOf(v); }
getChildViewAt(v, index) { return __webox.getChildViewAt(v, index.intValue()); }
getParentView(v) { return __webox.getParentView(v); }
addChildView(parent, child) { return __webox.addChildView(parent, child); }
removeChildView(parent, child) { return __webox.removeChildView(parent, child); }
removeViewFromParent(v) { return __webox.removeViewFromParent(v); }
removeAllChildViews(v) { return __webox.removeAllChildViews(v); }
getChildIndex(parent, child) { return __webox.getChildIndex(parent, child); }
countViewsInTree(root) { return __webox.countViewsInTree(root); }
getViewText(v) { return __webox.getViewText(v); }
setViewText(v, text) { return __webox.setViewText(v, text); }
appendViewText(v, text) { return __webox.appendViewText(v, text); }
getViewTextLength(v) { return __webox.getViewTextLength(v); }
getViewHintText(v) { return __webox.getViewHintText(v); }
setViewHintText(v, hint) { return __webox.setViewHintText(v, hint); }
getTextSizePx(v) { return __webox.getTextSizePx(v); }
setTextSizeSp(v, sp) { return __webox.setTextSizeSp(v, sp.doubleValue()); }
setTextSizePx(v, px) { return __webox.setTextSizePx(v, px.doubleValue()); }
setTextColorValue(v, color) { return __webox.setTextColorValue(v, color.intValue()); }
setTextColorHex(v, hex) { return __webox.setTextColorHex(v, hex); }
getTextColorValue(v) { return __webox.getTextColorValue(v); }
setTextBold(v, bold) { return __webox.setTextBold(v, bold); }
setTextItalic(v, italic) { return __webox.setTextItalic(v, italic); }
setTextStyleValue(v, style) { return __webox.setTextStyleValue(v, style.intValue()); }
setTextGravityValue(v, gravity) { return __webox.setTextGravityValue(v, gravity.intValue()); }
getTextGravityValue(v) { return __webox.getTextGravityValue(v); }
setTextMaxLines(v, maxLines) { return __webox.setTextMaxLines(v, maxLines.intValue()); }
getTextMaxLines(v) { return __webox.getTextMaxLines(v); }
setTextMinLines(v, minLines) { return __webox.setTextMinLines(v, minLines.intValue()); }
setTextSingleLine(v, singleLine) { return __webox.setTextSingleLine(v, singleLine); }
setTextAllCaps(v, allCaps) { return __webox.setTextAllCaps(v, allCaps); }
getTextLineCount(v) { return __webox.getTextLineCount(v); }
setTextLetterSpacing(v, spacing) { return __webox.setTextLetterSpacing(v, spacing.doubleValue()); }
getTextLetterSpacing(v) { return __webox.getTextLetterSpacing(v); }
setTextLineSpacing(v, addPx, mult) { return __webox.setTextLineSpacing(v, addPx.doubleValue(), mult.doubleValue()); }
setTextUnderline(v, underline) { return __webox.setTextUnderline(v, underline); }
setTextStrikeThrough(v, strike) { return __webox.setTextStrikeThrough(v, strike); }
setEditSelection(v, start, end) { return __webox.setEditSelection(v, start.intValue(), end.intValue()); }
getEditSelectionStart(v) { return __webox.getEditSelectionStart(v); }
getEditSelectionEnd(v) { return __webox.getEditSelectionEnd(v); }
selectAllEditText(v) { return __webox.selectAllEditText(v); }
setEditInputType(v, inputType) { return __webox.setEditInputType(v, inputType.intValue()); }
getEditInputType(v) { return __webox.getEditInputType(v); }
setImageFromFile(v, path) { return __webox.setImageFromFile(v, path); }
setImageScaleType(v, typeName) { return __webox.setImageScaleType(v, typeName); }
getImageScaleType(v) { return __webox.getImageScaleType(v); }
setImageTintColor(v, color) { return __webox.setImageTintColor(v, color.intValue()); }
clearImageTint(v) { return __webox.clearImageTint(v); }
getImageIntrinsicSize(v) { return __webox.getImageIntrinsicSize(v); }
setViewBackgroundColorValue(v, color) { return __webox.setViewBackgroundColorValue(v, color.intValue()); }
setViewBackgroundHex(v, hex) { return __webox.setViewBackgroundHex(v, hex); }
setViewCornerBackground(v, color, radiusDp) { return __webox.setViewCornerBackground(v, color.intValue(), radiusDp.doubleValue()); }
setViewStrokeBackground(v, bgColor, radiusDp, strokeWidthDp, strokeColor) { return __webox.setViewStrokeBackground(v, bgColor.intValue(), radiusDp.doubleValue(), strokeWidthDp.doubleValue(), strokeColor.intValue()); }
setViewGradientBackground(v, startColor, endColor, radiusDp) { return __webox.setViewGradientBackground(v, startColor.intValue(), endColor.intValue(), radiusDp.doubleValue()); }
setViewCircleBackground(v, color) { return __webox.setViewCircleBackground(v, color.intValue()); }
clearViewBackground(v) { return __webox.clearViewBackground(v); }
animateViewAlpha(v, toAlpha, durationMs) { return __webox.animateViewAlpha(v, toAlpha.doubleValue(), Long.parseLong(String.valueOf(durationMs))); }
animateViewTranslation(v, toX, toY, durationMs) { return __webox.animateViewTranslation(v, toX.doubleValue(), toY.doubleValue(), Long.parseLong(String.valueOf(durationMs))); }
animateViewScale(v, toScaleX, toScaleY, durationMs) { return __webox.animateViewScale(v, toScaleX.doubleValue(), toScaleY.doubleValue(), Long.parseLong(String.valueOf(durationMs))); }
animateViewRotation(v, toDegrees, durationMs) { return __webox.animateViewRotation(v, toDegrees.doubleValue(), Long.parseLong(String.valueOf(durationMs))); }
cancelViewAnimation(v) { return __webox.cancelViewAnimation(v); }
getViewScrollX(v) { return __webox.getViewScrollX(v); }
getViewScrollY(v) { return __webox.getViewScrollY(v); }
scrollViewTo(v, x, y) { return __webox.scrollViewTo(v, x.intValue(), y.intValue()); }
smoothScrollViewTo(v, x, y) { return __webox.smoothScrollViewTo(v, x.intValue(), y.intValue()); }
scrollViewToTop(v) { return __webox.scrollViewToTop(v); }
scrollViewToBottom(v) { return __webox.scrollViewToBottom(v); }
isViewChecked(v) { return __webox.isViewChecked(v); }
setViewChecked(v, checked) { return __webox.setViewChecked(v, checked); }
getViewProgress(v) { return __webox.getViewProgress(v); }
setViewProgress(v, progress) { return __webox.setViewProgress(v, progress.intValue()); }
getViewMaxProgress(v) { return __webox.getViewMaxProgress(v); }
viewToImageFile(v, path) { return __webox.viewToImageFile(v, path); }
activityToImageFile(activity, path) { return __webox.activityToImageFile(activity, path); }
getStatusBarHeightPx(v) { return __webox.getStatusBarHeightPx(v); }
getNavigationBarHeightPx(v) { return __webox.getNavigationBarHeightPx(v); }
getScreenWidthDp(v) { return __webox.getScreenWidthDp(v); }
getScreenHeightDp(v) { return __webox.getScreenHeightDp(v); }
getScreenOrientationName(v) { return __webox.getScreenOrientationName(v); }
getWindowBrightnessValue(activity) { return __webox.getWindowBrightnessValue(activity); }
setWindowBrightnessValue(activity, brightness) { return __webox.setWindowBrightnessValue(activity, brightness.doubleValue()); }
setKeepScreenOn(activity, on) { return __webox.setKeepScreenOn(activity, on); }
setStatusBarColorValue(activity, color) { return __webox.setStatusBarColorValue(activity, color.intValue()); }
setNavigationBarColorValue(activity, color) { return __webox.setNavigationBarColorValue(activity, color.intValue()); }
setActivityTitleText(activity, title) { return __webox.setActivityTitleText(activity, title); }
finishActivity(activity) { return __webox.finishActivity(activity); }
isKeyboardVisible(activity) { return __webox.isKeyboardVisible(activity); }
getFocusedView(activity) { return __webox.getFocusedView(activity); }
getFocusedViewText(activity) { return __webox.getFocusedViewText(activity); }
getFocusedViewClassName(activity) { return __webox.getFocusedViewClassName(activity); }
getRealScreenSize() { return __webox.getRealScreenSize(); }
getScreenRefreshRate() { return __webox.getScreenRefreshRate(); }
getBuildBrand() { return __webox.getBuildBrand(); }
getBuildManufacturer() { return __webox.getBuildManufacturer(); }
getBuildProduct() { return __webox.getBuildProduct(); }
getBuildDevice() { return __webox.getBuildDevice(); }
getBuildDisplay() { return __webox.getBuildDisplay(); }
getBuildId() { return __webox.getBuildId(); }
getBuildTime() { return __webox.getBuildTime(); }
getAndroidRelease() { return __webox.getAndroidRelease(); }
getAndroidSdkInt() { return __webox.getAndroidSdkInt(); }
getAndroidCodename() { return __webox.getAndroidCodename(); }
getAndroidSecurityPatch() { return __webox.getAndroidSecurityPatch(); }
getDeviceName() { return __webox.getDeviceName(); }
getScreenInches() { return __webox.getScreenInches(); }
getScreenResolutionText() { return __webox.getScreenResolutionText(); }
getScreenAspectRatio() { return __webox.getScreenAspectRatio(); }
getBatteryStatusText() { return __webox.getBatteryStatusText(); }
getBatteryHealthText() { return __webox.getBatteryHealthText(); }
getBatteryPluggedText() { return __webox.getBatteryPluggedText(); }
isBatteryPresent() { return __webox.isBatteryPresent(); }
getBatteryTechnology() { return __webox.getBatteryTechnology(); }
isWifiConnected() { return __webox.isWifiConnected(); }
isMobileConnected() { return __webox.isMobileConnected(); }
isVpnActive() { return __webox.isVpnActive(); }
isEthernetConnected() { return __webox.isEthernetConnected(); }
hasInternet() { return __webox.hasInternet(); }
isNetworkMetered() { return __webox.isNetworkMetered(); }
isNetworkRoaming() { return __webox.isNetworkRoaming(); }
getActiveNetworkTypeName() { return __webox.getActiveNetworkTypeName(); }
getDownstreamBandwidthKbps() { return __webox.getDownstreamBandwidthKbps(); }
getUpstreamBandwidthKbps() { return __webox.getUpstreamBandwidthKbps(); }
getWeChatInstallTime() { return __webox.getWeChatInstallTime(); }
getWeChatUpdateTime() { return __webox.getWeChatUpdateTime(); }
getAppInstallTime(packageName) { return __webox.getAppInstallTime(packageName); }
getAppUpdateTime(packageName) { return __webox.getAppUpdateTime(packageName); }
getAppVersionNameOf(packageName) { return __webox.getAppVersionNameOf(packageName); }
getAppVersionCodeOf(packageName) { return __webox.getAppVersionCodeOf(packageName); }
getAppLabelOf(packageName) { return __webox.getAppLabelOf(packageName); }
isSystemApp(packageName) { return __webox.isSystemApp(packageName); }
getInstalledAppCount() { return __webox.getInstalledAppCount(); }
getHostPackageName() { return __webox.getHostPackageName(); }
getHostTargetSdk() { return __webox.getHostTargetSdk(); }
getHostAppName() { return __webox.getHostAppName(); }
getHostDataDirPath() { return __webox.getHostDataDirPath(); }
getHostFilesDirPath() { return __webox.getHostFilesDirPath(); }
getHostCacheDirPath() { return __webox.getHostCacheDirPath(); }
getHostExternalFilesPath() { return __webox.getHostExternalFilesPath(); }
getSdcardPath() { return __webox.getSdcardPath(); }
isSdcardMounted() { return __webox.isSdcardMounted(); }
getDiskFreeForPath(path) { return __webox.getDiskFreeForPath(path); }
getDiskTotalForPath(path) { return __webox.getDiskTotalForPath(path); }
getSystemCountry() { return __webox.getSystemCountry(); }
getSystemLocaleTag() { return __webox.getSystemLocaleTag(); }
is24HourFormat() { return __webox.is24HourFormat(); }
getBootTimeMillis() { return __webox.getBootTimeMillis(); }
getCurrentTimeSeconds() { return __webox.getCurrentTimeSeconds(); }
getTimeZoneOffsetHours() { return __webox.getTimeZoneOffsetHours(); }
strLength(s) { return __webox.strLength(s); }
strIsEmpty(s) { return __webox.strIsEmpty(s); }
strIsBlank(s) { return __webox.strIsBlank(s); }
strTrim(s) { return __webox.strTrim(s); }
strUpper(s) { return __webox.strUpper(s); }
strLower(s) { return __webox.strLower(s); }
strCapitalize(s) { return __webox.strCapitalize(s); }
strReverse(s) { return __webox.strReverse(s); }
strRepeat(s, count) { return __webox.strRepeat(s, count.intValue()); }
strReplace(s, old, newVal) { return __webox.strReplace(s, old, newVal); }
strReplaceRegex(s, regex, newVal) { return __webox.strReplaceRegex(s, regex, newVal); }
strContains(s, sub) { return __webox.strContains(s, sub); }
strContainsIgnoreCase(s, sub) { return __webox.strContainsIgnoreCase(s, sub); }
strStartsWith(s, prefix) { return __webox.strStartsWith(s, prefix); }
strEndsWith(s, suffix) { return __webox.strEndsWith(s, suffix); }
strIndexOf(s, sub) { return __webox.strIndexOf(s, sub); }
strLastIndexOf(s, sub) { return __webox.strLastIndexOf(s, sub); }
strSubstring(s, start, end) { return __webox.strSubstring(s, start.intValue(), end.intValue()); }
strSubstringAfter(s, sep) { return __webox.strSubstringAfter(s, sep); }
strSubstringBefore(s, sep) { return __webox.strSubstringBefore(s, sep); }
strSubstringAfterLast(s, sep) { return __webox.strSubstringAfterLast(s, sep); }
strSubstringBeforeLast(s, sep) { return __webox.strSubstringBeforeLast(s, sep); }
strSplit(s, sep) { return __webox.strSplit(s, sep); }
strSplitLines(s) { return __webox.strSplitLines(s); }
strJoin(list, sep) { return __webox.strJoin(list, sep); }
strPadStart(s, length, pad) { return __webox.strPadStart(s, length.intValue(), pad); }
strPadEnd(s, length, pad) { return __webox.strPadEnd(s, length.intValue(), pad); }
strCountMatches(s, sub) { return __webox.strCountMatches(s, sub); }
strRemovePrefix(s, prefix) { return __webox.strRemovePrefix(s, prefix); }
strRemoveSuffix(s, suffix) { return __webox.strRemoveSuffix(s, suffix); }
strMatchesRegex(s, regex) { return __webox.strMatchesRegex(s, regex); }
strFindFirst(s, regex) { return __webox.strFindFirst(s, regex); }
strFindAll(s, regex) { return __webox.strFindAll(s, regex); }
strFindAllGroups(s, regex) { return __webox.strFindAllGroups(s, regex); }
strTruncate(s, maxLen, ellipsis) { return __webox.strTruncate(s, maxLen.intValue(), ellipsis); }
strMiddleEllipsis(s, maxLen) { return __webox.strMiddleEllipsis(s, maxLen.intValue()); }
strWordCount(s) { return __webox.strWordCount(s); }
strLineCount(s) { return __webox.strLineCount(s); }
strByteLength(s) { return __webox.strByteLength(s); }
strCharAt(s, index) { return __webox.strCharAt(s, index.intValue()); }
strFirstChars(s, n) { return __webox.strFirstChars(s, n.intValue()); }
strLastChars(s, n) { return __webox.strLastChars(s, n.intValue()); }
strKeepDigits(s) { return __webox.strKeepDigits(s); }
strKeepLetters(s) { return __webox.strKeepLetters(s); }
strRemoveAllRegex(s, regex) { return __webox.strRemoveAllRegex(s, regex); }
strIsNumeric(s) { return __webox.strIsNumeric(s); }
strIsDigits(s) { return __webox.strIsDigits(s); }
strIsLetters(s) { return __webox.strIsLetters(s); }
strContainsChinese(s) { return __webox.strContainsChinese(s); }
strCountChinese(s) { return __webox.strCountChinese(s); }
strIsEmail(s) { return __webox.strIsEmail(s); }
strIsPhoneCn(s) { return __webox.strIsPhoneCn(s); }
strIsUrl(s) { return __webox.strIsUrl(s); }
strMaskMiddle(s, head, tail) { return __webox.strMaskMiddle(s, head.intValue(), tail.intValue()); }
strCamelToSnake(s) { return __webox.strCamelToSnake(s); }
strSnakeToCamel(s) { return __webox.strSnakeToCamel(s); }
strStripHtml(s) { return __webox.strStripHtml(s); }
strEscapeHtml(s) { return __webox.strEscapeHtml(s); }
strUnescapeHtml(s) { return __webox.strUnescapeHtml(s); }
strToIntList(s, sep) { return __webox.strToIntList(s, sep); }
strDomainOfUrl(url) { return __webox.strDomainOfUrl(url); }
strFileNameOfUrl(url) { return __webox.strFileNameOfUrl(url); }
strLevenshtein(a, b) { return __webox.strLevenshtein(a, b); }
strSimilarity(a, b) { return __webox.strSimilarity(a, b); }
strFormat(format, args) { return __webox.strFormat(format, args); }
numClampInt(value, min, max) { return __webox.numClampInt(value.intValue(), min.intValue(), max.intValue()); }
numClampLong(value, min, max) { return __webox.numClampLong(Long.parseLong(String.valueOf(value)), Long.parseLong(String.valueOf(min)), Long.parseLong(String.valueOf(max))); }
numClampDouble(value, min, max) { return __webox.numClampDouble(value.doubleValue(), min.doubleValue(), max.doubleValue()); }
numAbsInt(value) { return __webox.numAbsInt(value.intValue()); }
numAbsLong(value) { return __webox.numAbsLong(Long.parseLong(String.valueOf(value))); }
numAbsDouble(value) { return __webox.numAbsDouble(value.doubleValue()); }
numMaxInt(a, b) { return __webox.numMaxInt(a.intValue(), b.intValue()); }
numMinInt(a, b) { return __webox.numMinInt(a.intValue(), b.intValue()); }
numPow(base, exp) { return __webox.numPow(base.doubleValue(), exp.doubleValue()); }
numSqrt(value) { return __webox.numSqrt(value.doubleValue()); }
numRound(value, digits) { return __webox.numRound(value.doubleValue(), digits.intValue()); }
numFloor(value) { return __webox.numFloor(value.doubleValue()); }
numCeil(value) { return __webox.numCeil(value.doubleValue()); }
numPercent(part, total) { return __webox.numPercent(part.doubleValue(), total.doubleValue()); }
numPercentText(part, total, digits) { return __webox.numPercentText(part.doubleValue(), total.doubleValue(), digits.intValue()); }
numFormatDecimal(value, digits) { return __webox.numFormatDecimal(value.doubleValue(), digits.intValue()); }
numFormatThousands(value) { return __webox.numFormatThousands(Long.parseLong(String.valueOf(value))); }
numFormatMoney(value) { return __webox.numFormatMoney(value.doubleValue()); }
numFormatCountCn(value) { return __webox.numFormatCountCn(Long.parseLong(String.valueOf(value))); }
numFormatBytes(bytes) { return __webox.numFormatBytes(Long.parseLong(String.valueOf(bytes))); }
numFormatDuration(ms) { return __webox.numFormatDuration(Long.parseLong(String.valueOf(ms))); }
numFormatDistance(meters) { return __webox.numFormatDistance(meters.doubleValue()); }
numToHex(value) { return __webox.numToHex(Long.parseLong(String.valueOf(value))); }
numFromHex(hex) { return __webox.numFromHex(hex); }
numToBinary(value) { return __webox.numToBinary(Long.parseLong(String.valueOf(value))); }
numToOctal(value) { return __webox.numToOctal(Long.parseLong(String.valueOf(value))); }
numRandomInt(min, max) { return __webox.numRandomInt(min.intValue(), max.intValue()); }
numRandomLong(min, max) { return __webox.numRandomLong(Long.parseLong(String.valueOf(min)), Long.parseLong(String.valueOf(max))); }
numRandomDouble() { return __webox.numRandomDouble(); }
numIsPrime(n) { return __webox.numIsPrime(Long.parseLong(String.valueOf(n))); }
numGcd(a, b) { return __webox.numGcd(Long.parseLong(String.valueOf(a)), Long.parseLong(String.valueOf(b))); }
numLcm(a, b) { return __webox.numLcm(Long.parseLong(String.valueOf(a)), Long.parseLong(String.valueOf(b))); }
numFactorial(n) { return __webox.numFactorial(n.intValue()); }
numDigitSum(n) { return __webox.numDigitSum(Long.parseLong(String.valueOf(n))); }
numIsEven(n) { return __webox.numIsEven(Long.parseLong(String.valueOf(n))); }
numIsOdd(n) { return __webox.numIsOdd(Long.parseLong(String.valueOf(n))); }
numParseInt(s, def) { return __webox.numParseInt(s, def.intValue()); }
numParseLong(s, def) { return __webox.numParseLong(s, Long.parseLong(String.valueOf(def))); }
numParseDouble(s, def) { return __webox.numParseDouble(s, def.doubleValue()); }
numSumList(list) { return __webox.numSumList(list); }
numAvgList(list) { return __webox.numAvgList(list); }
numMaxInList(list) { return __webox.numMaxInList(list); }
numMinInList(list) { return __webox.numMinInList(list); }
numMedianInList(list) { return __webox.numMedianInList(list); }
dateNowSeconds() { return __webox.dateNowSeconds(); }
dateParse(text, pattern) { return __webox.dateParse(text, pattern); }
dateAddDays(ms, days) { return __webox.dateAddDays(Long.parseLong(String.valueOf(ms)), days.intValue()); }
dateAddHours(ms, hours) { return __webox.dateAddHours(Long.parseLong(String.valueOf(ms)), hours.intValue()); }
dateAddMinutes(ms, minutes) { return __webox.dateAddMinutes(Long.parseLong(String.valueOf(ms)), minutes.intValue()); }
dateAddSeconds(ms, seconds) { return __webox.dateAddSeconds(Long.parseLong(String.valueOf(ms)), seconds.intValue()); }
dateAddWeeks(ms, weeks) { return __webox.dateAddWeeks(Long.parseLong(String.valueOf(ms)), weeks.intValue()); }
dateAddMonths(ms, months) { return __webox.dateAddMonths(Long.parseLong(String.valueOf(ms)), months.intValue()); }
dateAddYears(ms, years) { return __webox.dateAddYears(Long.parseLong(String.valueOf(ms)), years.intValue()); }
dateDiffDays(a, b) { return __webox.dateDiffDays(Long.parseLong(String.valueOf(a)), Long.parseLong(String.valueOf(b))); }
dateDiffHours(a, b) { return __webox.dateDiffHours(Long.parseLong(String.valueOf(a)), Long.parseLong(String.valueOf(b))); }
dateDiffMinutes(a, b) { return __webox.dateDiffMinutes(Long.parseLong(String.valueOf(a)), Long.parseLong(String.valueOf(b))); }
dateDiffSeconds(a, b) { return __webox.dateDiffSeconds(Long.parseLong(String.valueOf(a)), Long.parseLong(String.valueOf(b))); }
dateDiffYears(a, b) { return __webox.dateDiffYears(Long.parseLong(String.valueOf(a)), Long.parseLong(String.valueOf(b))); }
dateStartOfDay(ms) { return __webox.dateStartOfDay(Long.parseLong(String.valueOf(ms))); }
dateEndOfDay(ms) { return __webox.dateEndOfDay(Long.parseLong(String.valueOf(ms))); }
dateStartOfMonth(ms) { return __webox.dateStartOfMonth(Long.parseLong(String.valueOf(ms))); }
dateEndOfMonth(ms) { return __webox.dateEndOfMonth(Long.parseLong(String.valueOf(ms))); }
dateStartOfWeek(ms) { return __webox.dateStartOfWeek(Long.parseLong(String.valueOf(ms))); }
dateEndOfWeek(ms) { return __webox.dateEndOfWeek(Long.parseLong(String.valueOf(ms))); }
dateStartOfYear(ms) { return __webox.dateStartOfYear(Long.parseLong(String.valueOf(ms))); }
dateYearOf(ms) { return __webox.dateYearOf(Long.parseLong(String.valueOf(ms))); }
dateMonthOf(ms) { return __webox.dateMonthOf(Long.parseLong(String.valueOf(ms))); }
dateDayOf(ms) { return __webox.dateDayOf(Long.parseLong(String.valueOf(ms))); }
dateHourOf(ms) { return __webox.dateHourOf(Long.parseLong(String.valueOf(ms))); }
dateMinuteOf(ms) { return __webox.dateMinuteOf(Long.parseLong(String.valueOf(ms))); }
dateSecondOf(ms) { return __webox.dateSecondOf(Long.parseLong(String.valueOf(ms))); }
dateWeekdayOf(ms) { return __webox.dateWeekdayOf(Long.parseLong(String.valueOf(ms))); }
dateWeekdayTextCn(ms) { return __webox.dateWeekdayTextCn(Long.parseLong(String.valueOf(ms))); }
dateDayOfYearOf(ms) { return __webox.dateDayOfYearOf(Long.parseLong(String.valueOf(ms))); }
dateWeekOfYearOf(ms) { return __webox.dateWeekOfYearOf(Long.parseLong(String.valueOf(ms))); }
dateQuarterOf(ms) { return __webox.dateQuarterOf(Long.parseLong(String.valueOf(ms))); }
dateIsLeapYear(year) { return __webox.dateIsLeapYear(year.intValue()); }
dateDaysInMonth(year, month) { return __webox.dateDaysInMonth(year.intValue(), month.intValue()); }
dateIsToday(ms) { return __webox.dateIsToday(Long.parseLong(String.valueOf(ms))); }
dateIsYesterday(ms) { return __webox.dateIsYesterday(Long.parseLong(String.valueOf(ms))); }
dateIsTomorrow(ms) { return __webox.dateIsTomorrow(Long.parseLong(String.valueOf(ms))); }
dateIsThisWeek(ms) { return __webox.dateIsThisWeek(Long.parseLong(String.valueOf(ms))); }
dateIsThisMonth(ms) { return __webox.dateIsThisMonth(Long.parseLong(String.valueOf(ms))); }
dateIsWeekend(ms) { return __webox.dateIsWeekend(Long.parseLong(String.valueOf(ms))); }
dateIsSameDay(a, b) { return __webox.dateIsSameDay(Long.parseLong(String.valueOf(a)), Long.parseLong(String.valueOf(b))); }
dateFromYmd(year, month, day) { return __webox.dateFromYmd(year.intValue(), month.intValue(), day.intValue()); }
dateFromYmdHms(year, month, day, hour, minute, second) { return __webox.dateFromYmdHms(year.intValue(), month.intValue(), day.intValue(), hour.intValue(), minute.intValue(), second.intValue()); }
dateAgeYears(birthMs) { return __webox.dateAgeYears(Long.parseLong(String.valueOf(birthMs))); }
dateTimeAgoText(ms) { return __webox.dateTimeAgoText(Long.parseLong(String.valueOf(ms))); }
dateFormatCn(ms) { return __webox.dateFormatCn(Long.parseLong(String.valueOf(ms))); }
dateTodayText(pattern) { return __webox.dateTodayText(pattern); }
listSizeOf(list) { return __webox.listSizeOf(list); }
listIsEmptyOf(list) { return __webox.listIsEmptyOf(list); }
listGetAt(list, index) { return __webox.listGetAt(list, index.intValue()); }
listGetStringAt(list, index, def) { return __webox.listGetStringAt(list, index.intValue(), def); }
listFirstOf(list) { return __webox.listFirstOf(list); }
listLastOf(list) { return __webox.listLastOf(list); }
listContainsValue(list, value) { return __webox.listContainsValue(list, value); }
listIndexOfValue(list, value) { return __webox.listIndexOfValue(list, value); }
listReversedOf(list) { return __webox.listReversedOf(list); }
listSortedStrings(list) { return __webox.listSortedStrings(list); }
listSortedNumbers(list) { return __webox.listSortedNumbers(list); }
listDistinctValues(list) { return __webox.listDistinctValues(list); }
listTakeOf(list, n) { return __webox.listTakeOf(list, n.intValue()); }
listDropOf(list, n) { return __webox.listDropOf(list, n.intValue()); }
listChunkedOf(list, size) { return __webox.listChunkedOf(list, size.intValue()); }
listFilterContains(list, keyword) { return __webox.listFilterContains(list, keyword); }
listRandomItem(list) { return __webox.listRandomItem(list); }
listShuffledOf(list) { return __webox.listShuffledOf(list); }
listCountValue(list, value) { return __webox.listCountValue(list, value); }
listColumnOf(maps, key) { return __webox.listColumnOf(maps, key); }
listSortMapsByKey(maps, key, desc) { return __webox.listSortMapsByKey(maps, key, desc); }
listFilterMaps(maps, key, value) { return __webox.listFilterMaps(maps, key, value); }
mapGetString(map, key, def) { return __webox.mapGetString(map, key, def); }
mapGetInt(map, key, def) { return __webox.mapGetInt(map, key, def.intValue()); }
mapGetLong(map, key, def) { return __webox.mapGetLong(map, key, Long.parseLong(String.valueOf(def))); }
mapGetDouble(map, key, def) { return __webox.mapGetDouble(map, key, def.doubleValue()); }
mapGetBoolean(map, key, def) { return __webox.mapGetBoolean(map, key, def); }
mapHasKey(map, key) { return __webox.mapHasKey(map, key); }
mapKeysOf(map) { return __webox.mapKeysOf(map); }
mapSizeOf(map) { return __webox.mapSizeOf(map); }
jsonGetStr(text, key, def) { return __webox.jsonGetStr(text, key, def); }
jsonGetIntValue(text, key, def) { return __webox.jsonGetIntValue(text, key, def.intValue()); }
jsonGetLongValue(text, key, def) { return __webox.jsonGetLongValue(text, key, Long.parseLong(String.valueOf(def))); }
jsonGetDoubleValue(text, key, def) { return __webox.jsonGetDoubleValue(text, key, def.doubleValue()); }
jsonGetBoolValue(text, key, def) { return __webox.jsonGetBoolValue(text, key, def); }
jsonGetObjText(text, key) { return __webox.jsonGetObjText(text, key); }
jsonGetArrText(text, key) { return __webox.jsonGetArrText(text, key); }
jsonArrLength(arrText) { return __webox.jsonArrLength(arrText); }
jsonArrItemText(arrText, index) { return __webox.jsonArrItemText(arrText, index.intValue()); }
jsonArrToStrList(arrText) { return __webox.jsonArrToStrList(arrText); }
jsonKeysOf(text) { return __webox.jsonKeysOf(text); }
jsonHasKey(text, key) { return __webox.jsonHasKey(text, key); }
jsonIsValid(text) { return __webox.jsonIsValid(text); }
jsonPretty(text) { return __webox.jsonPretty(text); }
jsonGetPath(text, path) { return __webox.jsonGetPath(text, path); }
jsonRemoveKey(text, key) { return __webox.jsonRemoveKey(text, key); }
jsonPutValue(text, key, value) { return __webox.jsonPutValue(text, key, value); }
jsonMerge(a, b) { return __webox.jsonMerge(a, b); }
jsonFlatten(text) { return __webox.jsonFlatten(text); }
fileLineCount(path) { return __webox.fileLineCount(path); }
fileReadLines(path) { return __webox.fileReadLines(path); }
fileReadFirstLines(path, n) { return __webox.fileReadFirstLines(path, n.intValue()); }
fileReadLastLines(path, n) { return __webox.fileReadLastLines(path, n.intValue()); }
fileTreeSize(path) { return __webox.fileTreeSize(path); }
fileCountInTree(path, recursive) { return __webox.fileCountInTree(path, recursive); }
fileListByExt(dir, ext) { return __webox.fileListByExt(dir, ext); }
fileListSortedByTime(dir, newestFirst) { return __webox.fileListSortedByTime(dir, newestFirst); }
fileNewestInDir(dir) { return __webox.fileNewestInDir(dir); }
fileOldestInDir(dir) { return __webox.fileOldestInDir(dir); }
fileFindByName(dir, namePart, recursive) { return __webox.fileFindByName(dir, namePart, recursive); }
fileMimeType(path) { return __webox.fileMimeType(path); }
fileIsEmptyFile(path) { return __webox.fileIsEmptyFile(path); }
fileParentPath(path) { return __webox.fileParentPath(path); }
fileNameNoExt(path) { return __webox.fileNameNoExt(path); }
fileToBase64(path) { return __webox.fileToBase64(path); }
fileWriteBase64(path, base64) { return __webox.fileWriteBase64(path, base64); }
fileAppendLine(path, line) { return __webox.fileAppendLine(path, line); }
fileCopyDir(src, dst) { return __webox.fileCopyDir(src, dst); }
fileHumanSize(path) { return __webox.fileHumanSize(path); }
fileTouch(path) { return __webox.fileTouch(path); }
fileSetModified(path, ms) { return __webox.fileSetModified(path, Long.parseLong(String.valueOf(ms))); }
zipEntryList(zipPath) { return __webox.zipEntryList(zipPath); }
zipEntryCount(zipPath) { return __webox.zipEntryCount(zipPath); }
colorParse(hex) { return __webox.colorParse(hex); }
colorToHex(color) { return __webox.colorToHex(color.intValue()); }
colorRedOf(color) { return __webox.colorRedOf(color.intValue()); }
colorGreenOf(color) { return __webox.colorGreenOf(color.intValue()); }
colorBlueOf(color) { return __webox.colorBlueOf(color.intValue()); }
colorAlphaOf(color) { return __webox.colorAlphaOf(color.intValue()); }
colorArgbOf(a, r, g, b) { return __webox.colorArgbOf(a.intValue(), r.intValue(), g.intValue(), b.intValue()); }
colorRgbOf(r, g, b) { return __webox.colorRgbOf(r.intValue(), g.intValue(), b.intValue()); }
colorBlend(c1, c2, ratio) { return __webox.colorBlend(c1.intValue(), c2.intValue(), ratio.doubleValue()); }
colorDarken(color, factor) { return __webox.colorDarken(color.intValue(), factor.doubleValue()); }
colorLighten(color, factor) { return __webox.colorLighten(color.intValue(), factor.doubleValue()); }
colorWithAlpha(color, alpha) { return __webox.colorWithAlpha(color.intValue(), alpha.intValue()); }
colorIsDark(color) { return __webox.colorIsDark(color.intValue()); }
textSha512(text) { return __webox.textSha512(text); }
fileSha512(path) { return __webox.fileSha512(path); }
textHmacSha256(text, key) { return __webox.textHmacSha256(text, key); }
textCrc32(text) { return __webox.textCrc32(text); }
fileCrc32(path) { return __webox.fileCrc32(path); }
textHexEncode(text) { return __webox.textHexEncode(text); }
textHexDecode(hex) { return __webox.textHexDecode(hex); }
textGzipBase64(text) { return __webox.textGzipBase64(text); }
textUngzipBase64(base64) { return __webox.textUngzipBase64(base64); }
textAesEncrypt(text, password) { return __webox.textAesEncrypt(text, password); }
textAesDecrypt(base64, password) { return __webox.textAesDecrypt(base64, password); }
imageWidthOf(path) { return __webox.imageWidthOf(path); }
imageHeightOf(path) { return __webox.imageHeightOf(path); }
imageMimeOf(path) { return __webox.imageMimeOf(path); }
imageScaleToFile(src, dst, maxSize, quality) { return __webox.imageScaleToFile(src, dst, maxSize.intValue(), quality.intValue()); }
imageRotateToFile(src, dst, degrees, quality) { return __webox.imageRotateToFile(src, dst, degrees.intValue(), quality.intValue()); }
getSelfNickname() { return __webox.getSelfNickname(); }
getSelfGender() { return __webox.getSelfGender(); }
getSelfGenderText() { return __webox.getSelfGenderText(); }
getSelfSignature() { return __webox.getSelfSignature(); }
getSelfCity() { return __webox.getSelfCity(); }
getSelfProvince() { return __webox.getSelfProvince(); }
getSelfCountryCode() { return __webox.getSelfCountryCode(); }
getSelfAvatarUrl() { return __webox.getSelfAvatarUrl(); }
getSelfAvatarSmallUrl() { return __webox.getSelfAvatarSmallUrl(); }
getSelfDisplayName() { return __webox.getSelfDisplayName(); }
getSelfConfigValue(key) { return __webox.getSelfConfigValue(key.intValue()); }
isGroupTalker(talker) { return __webox.isGroupTalker(talker); }
isImChatroomTalker(talker) { return __webox.isImChatroomTalker(talker); }
isOpenImTalker(talker) { return __webox.isOpenImTalker(talker); }
isFileHelperTalker(talker) { return __webox.isFileHelperTalker(talker); }
isSystemTalker(talker) { return __webox.isSystemTalker(talker); }
isPrivateTalker(talker) { return __webox.isPrivateTalker(talker); }
getTalkerType(talker) { return __webox.getTalkerType(talker); }
getCurrentChatType() { return __webox.getCurrentChatType(); }
querySqlCount(sql) { return __webox.querySqlCount(sql); }
querySqlFirstValue(sql) { return __webox.querySqlFirstValue(sql); }
querySqlColumn(sql) { return __webox.querySqlColumn(sql); }
querySnsSqlCount(sql) { return __webox.querySnsSqlCount(sql); }
querySnsSqlFirstValue(sql) { return __webox.querySnsSqlFirstValue(sql); }
querySnsSqlColumn(sql) { return __webox.querySnsSqlColumn(sql); }
isMainThread() { return __webox.isMainThread(); }
getCurrentThreadName() { return __webox.getCurrentThreadName(); }
getActiveThreadCount() { return __webox.getActiveThreadCount(); }
    
// ===== 第十四批 =====
getMsgQuoteSvrId(msgId) { return __webox.getMsgQuoteSvrId(Long.parseLong(String.valueOf(msgId))); }
getMsgQuoteSource(msgId) { return __webox.getMsgQuoteSource(Long.parseLong(String.valueOf(msgId))); }
getMsgQuoteTalker(msgId) { return __webox.getMsgQuoteTalker(Long.parseLong(String.valueOf(msgId))); }
getMsgQuoteSvrIdBySvrId(svrId) { return __webox.getMsgQuoteSvrIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgQuoteSourceBySvrId(svrId) { return __webox.getMsgQuoteSourceBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgQuoteTalkerBySvrId(svrId) { return __webox.getMsgQuoteTalkerBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgPatChatUser(msgId) { return __webox.getMsgPatChatUser(Long.parseLong(String.valueOf(msgId))); }
getMsgPatReadStatus(msgId) { return __webox.getMsgPatReadStatus(Long.parseLong(String.valueOf(msgId))); }
getMsgPatRecordNum(msgId) { return __webox.getMsgPatRecordNum(Long.parseLong(String.valueOf(msgId))); }
getMsgPatSvrId(msgId) { return __webox.getMsgPatSvrId(Long.parseLong(String.valueOf(msgId))); }
getMsgPatChatUserBySvrId(svrId) { return __webox.getMsgPatChatUserBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgPatReadStatusBySvrId(svrId) { return __webox.getMsgPatReadStatusBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgPatRecordNumBySvrId(svrId) { return __webox.getMsgPatRecordNumBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgPatSvrIdBySvrId(svrId) { return __webox.getMsgPatSvrIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgXmlTag(msgId, tag) { return __webox.getMsgXmlTag(Long.parseLong(String.valueOf(msgId)), tag); }
getMsgXmlSection(msgId, tag) { return __webox.getMsgXmlSection(Long.parseLong(String.valueOf(msgId)), tag); }
getMsgXmlAttr(msgId, tag, attr) { return __webox.getMsgXmlAttr(Long.parseLong(String.valueOf(msgId)), tag, attr); }
getMsgAppTag(msgId, tag) { return __webox.getMsgAppTag(Long.parseLong(String.valueOf(msgId)), tag); }
getMsgXmlTagBySvrId(svrId, tag) { return __webox.getMsgXmlTagBySvrId(Long.parseLong(String.valueOf(svrId)), tag); }
getMsgXmlSectionBySvrId(svrId, tag) { return __webox.getMsgXmlSectionBySvrId(Long.parseLong(String.valueOf(svrId)), tag); }
getMsgXmlAttrBySvrId(svrId, tag, attr) { return __webox.getMsgXmlAttrBySvrId(Long.parseLong(String.valueOf(svrId)), tag, attr); }
getMsgAppTagBySvrId(svrId, tag) { return __webox.getMsgAppTagBySvrId(Long.parseLong(String.valueOf(svrId)), tag); }
getMsgImageLength(msgId) { return __webox.getMsgImageLength(Long.parseLong(String.valueOf(msgId))); }
getMsgImageThumbLength(msgId) { return __webox.getMsgImageThumbLength(Long.parseLong(String.valueOf(msgId))); }
getMsgImageThumbWidth(msgId) { return __webox.getMsgImageThumbWidth(Long.parseLong(String.valueOf(msgId))); }
getMsgImageThumbHeight(msgId) { return __webox.getMsgImageThumbHeight(Long.parseLong(String.valueOf(msgId))); }
getMsgImageEncryVer(msgId) { return __webox.getMsgImageEncryVer(Long.parseLong(String.valueOf(msgId))); }
getMsgImageOriginMd5(msgId) { return __webox.getMsgImageOriginMd5(Long.parseLong(String.valueOf(msgId))); }
getMsgImageHevcMidSize(msgId) { return __webox.getMsgImageHevcMidSize(Long.parseLong(String.valueOf(msgId))); }
getMsgImageThumbKey(msgId) { return __webox.getMsgImageThumbKey(Long.parseLong(String.valueOf(msgId))); }
getMsgSysType(msgId) { return __webox.getMsgSysType(Long.parseLong(String.valueOf(msgId))); }
getMsgSysTemplate(msgId) { return __webox.getMsgSysTemplate(Long.parseLong(String.valueOf(msgId))); }
getMsgSysTypeBySvrId(svrId) { return __webox.getMsgSysTypeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgSysTemplateBySvrId(svrId) { return __webox.getMsgSysTemplateBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgEmojiMd5(msgId) { return __webox.getMsgEmojiMd5(Long.parseLong(String.valueOf(msgId))); }
getMsgEmojiMd5BySvrId(svrId) { return __webox.getMsgEmojiMd5BySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTalkerId(msgId) { return __webox.getMsgTalkerId(Long.parseLong(String.valueOf(msgId))); }
getMsgSeq(msgId) { return __webox.getMsgSeq(Long.parseLong(String.valueOf(msgId))); }
getMsgTalkerIdBySvrId(svrId) { return __webox.getMsgTalkerIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgSeqBySvrId(svrId) { return __webox.getMsgSeqBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferTransactionId(msgId) { return __webox.getMsgTransferTransactionId(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferId(msgId) { return __webox.getMsgTransferId(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferBeginTime(msgId) { return __webox.getMsgTransferBeginTime(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferPayer(msgId) { return __webox.getMsgTransferPayer(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferReceiver(msgId) { return __webox.getMsgTransferReceiver(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferInvalidTime(msgId) { return __webox.getMsgTransferInvalidTime(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferFeeDesc(msgId) { return __webox.getMsgTransferFeeDesc(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferTotalFee(msgId) { return __webox.getMsgTransferTotalFee(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferFeeType(msgId) { return __webox.getMsgTransferFeeType(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferMemo(msgId) { return __webox.getMsgTransferMemo(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferPaySubtype(msgId) { return __webox.getMsgTransferPaySubtype(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferTransactionIdBySvrId(svrId) { return __webox.getMsgTransferTransactionIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferIdBySvrId(svrId) { return __webox.getMsgTransferIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferBeginTimeBySvrId(svrId) { return __webox.getMsgTransferBeginTimeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferPayerBySvrId(svrId) { return __webox.getMsgTransferPayerBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferReceiverBySvrId(svrId) { return __webox.getMsgTransferReceiverBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferInvalidTimeBySvrId(svrId) { return __webox.getMsgTransferInvalidTimeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferFeeDescBySvrId(svrId) { return __webox.getMsgTransferFeeDescBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferTotalFeeBySvrId(svrId) { return __webox.getMsgTransferTotalFeeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferFeeTypeBySvrId(svrId) { return __webox.getMsgTransferFeeTypeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferMemoBySvrId(svrId) { return __webox.getMsgTransferMemoBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferPaySubtypeBySvrId(svrId) { return __webox.getMsgTransferPaySubtypeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgTransferMap(msgId) { return __webox.getMsgTransferMap(Long.parseLong(String.valueOf(msgId))); }
getMsgTransferMapBySvrId(svrId) { return __webox.getMsgTransferMapBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketSendId(msgId) { return __webox.getMsgRedPacketSendId(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketNativeUrl(msgId) { return __webox.getMsgRedPacketNativeUrl(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketType(msgId) { return __webox.getMsgRedPacketType(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketChannelId(msgId) { return __webox.getMsgRedPacketChannelId(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketSceneId(msgId) { return __webox.getMsgRedPacketSceneId(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketWish(msgId) { return __webox.getMsgRedPacketWish(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketSenderTitle(msgId) { return __webox.getMsgRedPacketSenderTitle(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketHeadImgUrl(msgId) { return __webox.getMsgRedPacketHeadImgUrl(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketSendIdBySvrId(svrId) { return __webox.getMsgRedPacketSendIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketNativeUrlBySvrId(svrId) { return __webox.getMsgRedPacketNativeUrlBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketTypeBySvrId(svrId) { return __webox.getMsgRedPacketTypeBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketChannelIdBySvrId(svrId) { return __webox.getMsgRedPacketChannelIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketSceneIdBySvrId(svrId) { return __webox.getMsgRedPacketSceneIdBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketWishBySvrId(svrId) { return __webox.getMsgRedPacketWishBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketSenderTitleBySvrId(svrId) { return __webox.getMsgRedPacketSenderTitleBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketHeadImgUrlBySvrId(svrId) { return __webox.getMsgRedPacketHeadImgUrlBySvrId(Long.parseLong(String.valueOf(svrId))); }
getMsgRedPacketMap(msgId) { return __webox.getMsgRedPacketMap(Long.parseLong(String.valueOf(msgId))); }
getMsgRedPacketMapBySvrId(svrId) { return __webox.getMsgRedPacketMapBySvrId(Long.parseLong(String.valueOf(svrId))); }
countMessagesByTypeSince(talker, type, sinceMs) { return __webox.countMessagesByTypeSince(talker, type.intValue(), Long.parseLong(String.valueOf(sinceMs))); }
getMessagesByTypeSince(talker, type, sinceMs, limit) { return __webox.getMessagesByTypeSince(talker, type.intValue(), Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
countMessagesByTypeBetween(talker, type, startMs, endMs) { return __webox.countMessagesByTypeBetween(talker, type.intValue(), Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs))); }
getMessagesByTypeBetween(talker, type, startMs, endMs, limit) { return __webox.getMessagesByTypeBetween(talker, type.intValue(), Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs)), limit.intValue()); }
countAllMessagesByTypeSince(type, sinceMs) { return __webox.countAllMessagesByTypeSince(type.intValue(), Long.parseLong(String.valueOf(sinceMs))); }
getAllMessagesByTypeSince(type, sinceMs, limit) { return __webox.getAllMessagesByTypeSince(type.intValue(), Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
countMessagesFromSenderByType(talker, wxid, type) { return __webox.countMessagesFromSenderByType(talker, wxid, type.intValue()); }
getMessagesFromSenderByType(talker, wxid, type, limit) { return __webox.getMessagesFromSenderByType(talker, wxid, type.intValue(), limit.intValue()); }
countSentMessagesByType(type) { return __webox.countSentMessagesByType(type.intValue()); }
getSentMessagesByType(type, limit) { return __webox.getSentMessagesByType(type.intValue(), limit.intValue()); }
countReceivedMessagesByType(type) { return __webox.countReceivedMessagesByType(type.intValue()); }
getReceivedMessagesByType(type, limit) { return __webox.getReceivedMessagesByType(type.intValue(), limit.intValue()); }
countMyMessagesByType(talker, type) { return __webox.countMyMessagesByType(talker, type.intValue()); }
countTheirMessagesByType(talker, type) { return __webox.countTheirMessagesByType(talker, type.intValue()); }
searchMessagesByType(keyword, type, limit) { return __webox.searchMessagesByType(keyword, type.intValue(), limit.intValue()); }
searchMessagesInTalkerByType(talker, keyword, type, limit) { return __webox.searchMessagesInTalkerByType(talker, keyword, type.intValue(), limit.intValue()); }
countKeywordMessagesByType(talker, keyword, type) { return __webox.countKeywordMessagesByType(talker, keyword, type.intValue()); }
getImageMessagesBetween(talker, startMs, endMs, limit) { return __webox.getImageMessagesBetween(talker, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs)), limit.intValue()); }
countImageMessagesBetween(talker, startMs, endMs) { return __webox.countImageMessagesBetween(talker, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs))); }
getVideoMessagesBetween(talker, startMs, endMs, limit) { return __webox.getVideoMessagesBetween(talker, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs)), limit.intValue()); }
countVideoMessagesBetween(talker, startMs, endMs) { return __webox.countVideoMessagesBetween(talker, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs))); }
getVoiceMessagesBetween(talker, startMs, endMs, limit) { return __webox.getVoiceMessagesBetween(talker, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs)), limit.intValue()); }
countVoiceMessagesBetween(talker, startMs, endMs) { return __webox.countVoiceMessagesBetween(talker, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs))); }
countSentMessagesSince(sinceMs) { return __webox.countSentMessagesSince(Long.parseLong(String.valueOf(sinceMs))); }
getSentMessagesSince(sinceMs, limit) { return __webox.getSentMessagesSince(Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
countReceivedMessagesSince(sinceMs) { return __webox.countReceivedMessagesSince(Long.parseLong(String.valueOf(sinceMs))); }
getReceivedMessagesSince(sinceMs, limit) { return __webox.getReceivedMessagesSince(Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
getMyMessagesSince(talker, sinceMs, limit) { return __webox.getMyMessagesSince(talker, Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
countMyMessagesSince(talker, sinceMs) { return __webox.countMyMessagesSince(talker, Long.parseLong(String.valueOf(sinceMs))); }
getTheirMessagesSince(talker, sinceMs, limit) { return __webox.getTheirMessagesSince(talker, Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
countTheirMessagesSince(talker, sinceMs) { return __webox.countTheirMessagesSince(talker, Long.parseLong(String.valueOf(sinceMs))); }
getAtMeMessages(talker, limit) { return __webox.getAtMeMessages(talker, limit.intValue()); }
countAtMeMessages(talker) { return __webox.countAtMeMessages(talker); }
getAllAtMeMessages(limit) { return __webox.getAllAtMeMessages(limit.intValue()); }
getMessagesBeforeId(talker, msgId, limit) { return __webox.getMessagesBeforeId(talker, Long.parseLong(String.valueOf(msgId)), limit.intValue()); }
getKeywordNthMessage(talker, keyword, n) { return __webox.getKeywordNthMessage(talker, keyword, n.intValue()); }
getKeywordMessageIds(talker, keyword, limit) { return __webox.getKeywordMessageIds(talker, keyword, limit.intValue()); }
searchSentMessages(keyword, limit) { return __webox.searchSentMessages(keyword, limit.intValue()); }
exportMessagesTextRange(talker, startMs, endMs, limit) { return __webox.exportMessagesTextRange(talker, Long.parseLong(String.valueOf(startMs)), Long.parseLong(String.valueOf(endMs)), limit.intValue()); }
exportMessagesTextByType(talker, type, limit) { return __webox.exportMessagesTextByType(talker, type.intValue(), limit.intValue()); }
exportMessagesTextSince(talker, sinceMs, limit) { return __webox.exportMessagesTextSince(talker, Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
getGroupTopSpeakersSince(roomId, sinceMs, limit) { return __webox.getGroupTopSpeakersSince(roomId, Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
getGroupMemberMessageCountSince(roomId, wxid, sinceMs) { return __webox.getGroupMemberMessageCountSince(roomId, wxid, Long.parseLong(String.valueOf(sinceMs))); }
getAllMessageCountByDay(days) { return __webox.getAllMessageCountByDay(days.intValue()); }
getAllMessageCountByMonth() { return __webox.getAllMessageCountByMonth(); }
countMessagesThisYear() { return __webox.countMessagesThisYear(); }
countMessagesThisYearIn(talker) { return __webox.countMessagesThisYearIn(talker); }
getMessagesThisYear(talker, limit) { return __webox.getMessagesThisYear(talker, limit.intValue()); }
getAllMessagesThisWeek(limit) { return __webox.getAllMessagesThisWeek(limit.intValue()); }
getAllMessagesThisMonth(limit) { return __webox.getAllMessagesThisMonth(limit.intValue()); }
getMessageCountByWeekday(talker) { return __webox.getMessageCountByWeekday(talker); }
getBusiestWeekday(talker) { return __webox.getBusiestWeekday(talker); }
getDistinctMsgTypes(talker) { return __webox.getDistinctMsgTypes(talker); }
countDistinctMsgTypes(talker) { return __webox.countDistinctMsgTypes(talker); }
getDistinctSenders(roomId) { return __webox.getDistinctSenders(roomId); }
countDistinctSenders(roomId) { return __webox.countDistinctSenders(roomId); }
getShortestMessage(talker) { return __webox.getShortestMessage(talker); }
getTopTalkersSince(sinceMs, limit) { return __webox.getTopTalkersSince(Long.parseLong(String.valueOf(sinceMs)), limit.intValue()); }
getSnsByUserAndType(userName, contentType, limit) { return __webox.getSnsByUserAndType(userName, contentType.intValue(), limit.intValue()); }
countSnsByUserAndType(userName, contentType) { return __webox.countSnsByUserAndType(userName, contentType.intValue()); }
getSnsByUserSince(userName, sinceSec, limit) { return __webox.getSnsByUserSince(userName, Long.parseLong(String.valueOf(sinceSec)), limit.intValue()); }
getSnsByUserBetween(userName, startSec, endSec, limit) { return __webox.getSnsByUserBetween(userName, Long.parseLong(String.valueOf(startSec)), Long.parseLong(String.valueOf(endSec)), limit.intValue()); }
countSnsByUserBetween(userName, startSec, endSec) { return __webox.countSnsByUserBetween(userName, Long.parseLong(String.valueOf(startSec)), Long.parseLong(String.valueOf(endSec))); }
searchSnsByUserAndKeyword(userName, keyword, limit) { return __webox.searchSnsByUserAndKeyword(userName, keyword, limit.intValue()); }
searchSnsByKeywordAndType(keyword, contentType, limit) { return __webox.searchSnsByKeywordAndType(keyword, contentType.intValue(), limit.intValue()); }
countSnsByContentType(contentType) { return __webox.countSnsByContentType(contentType.intValue()); }
getSnsByTypeBetween(contentType, startSec, endSec, limit) { return __webox.getSnsByTypeBetween(contentType.intValue(), Long.parseLong(String.valueOf(startSec)), Long.parseLong(String.valueOf(endSec)), limit.intValue()); }
getSnsListBefore(beforeSec, limit) { return __webox.getSnsListBefore(Long.parseLong(String.valueOf(beforeSec)), limit.intValue()); }
getSnsByUserBefore(userName, beforeSec, limit) { return __webox.getSnsByUserBefore(userName, Long.parseLong(String.valueOf(beforeSec)), limit.intValue()); }
getCachedSnsBefore(beforeSec, limit) { return __webox.getCachedSnsBefore(Long.parseLong(String.valueOf(beforeSec)), limit.intValue()); }
getMySnsComments(limit) { return __webox.getMySnsComments(limit.intValue()); }
countMySnsComments() { return __webox.countMySnsComments(); }
getMySnsLikesGiven(limit) { return __webox.getMySnsLikesGiven(limit.intValue()); }
getMyLikedSnsList(limit) { return __webox.getMyLikedSnsList(limit.intValue()); }
getTopLikersOfMe(limit) { return __webox.getTopLikersOfMe(limit.intValue()); }
getTopCommentersOfMe(limit) { return __webox.getTopCommentersOfMe(limit.intValue()); }
getLikesReceivedFrom(userName) { return __webox.getLikesReceivedFrom(userName); }
getCommentCountWith(userName) { return __webox.getCommentCountWith(userName); }
getSnsCommentsReceivedList(limit) { return __webox.getSnsCommentsReceivedList(limit.intValue()); }
getSnsLikesReceivedList(limit) { return __webox.getSnsLikesReceivedList(limit.intValue()); }
getSnsCommentMapById(commentSvrId) { return __webox.getSnsCommentMapById(Long.parseLong(String.valueOf(commentSvrId))); }
getSnsCommentFieldById(commentSvrId, field) { return __webox.getSnsCommentFieldById(Long.parseLong(String.valueOf(commentSvrId)), field); }
getSnsCommentTextById(commentSvrId) { return __webox.getSnsCommentTextById(Long.parseLong(String.valueOf(commentSvrId))); }
getSnsCommentAuthorById(commentSvrId) { return __webox.getSnsCommentAuthorById(Long.parseLong(String.valueOf(commentSvrId))); }
getSnsCommentTimeById(commentSvrId) { return __webox.getSnsCommentTimeById(Long.parseLong(String.valueOf(commentSvrId))); }
getSnsCommentTypeById(commentSvrId) { return __webox.getSnsCommentTypeById(Long.parseLong(String.valueOf(commentSvrId))); }
getSnsIdByCommentId(commentSvrId) { return __webox.getSnsIdByCommentId(Long.parseLong(String.valueOf(commentSvrId))); }
isSnsCommentLikeById(commentSvrId) { return __webox.isSnsCommentLikeById(Long.parseLong(String.valueOf(commentSvrId))); }
getSnsCommentTextList(snsId, limit) { return __webox.getSnsCommentTextList(Long.parseLong(String.valueOf(snsId)), limit.intValue()); }
getCommentsByUserGlobal(userName, limit) { return __webox.getCommentsByUserGlobal(userName, limit.intValue()); }
countCommentsByUserGlobal(userName) { return __webox.countCommentsByUserGlobal(userName); }
getSnsAuthorRanking(limit) { return __webox.getSnsAuthorRanking(limit.intValue()); }
getSnsMediaUrlsByUser(userName, limit) { return __webox.getSnsMediaUrlsByUser(userName, limit.intValue()); }
getSnsMediaByType(snsId, mediaType) { return __webox.getSnsMediaByType(Long.parseLong(String.valueOf(snsId)), mediaType.intValue()); }
exportSnsTextByUser(userName, limit) { return __webox.exportSnsTextByUser(userName, limit.intValue()); }
getCachedSnsBetween(startSec, endSec, limit) { return __webox.getCachedSnsBetween(Long.parseLong(String.valueOf(startSec)), Long.parseLong(String.valueOf(endSec)), limit.intValue()); }
searchCachedSnsByUser(userName, keyword, limit) { return __webox.searchCachedSnsByUser(userName, keyword, limit.intValue()); }
getDeletedSnsCountByUser(userName) { return __webox.getDeletedSnsCountByUser(userName); }
getCachedSnsByUserAndType(userName, contentType, limit) { return __webox.getCachedSnsByUserAndType(userName, contentType.intValue(), limit.intValue()); }
exportCachedSnsText(limit) { return __webox.exportCachedSnsText(limit.intValue()); }
getGroupField(roomId, field) { return __webox.getGroupField(roomId, field); }
getGroupsOfMemberInfos(wxid, limit) { return __webox.getGroupsOfMemberInfos(wxid, limit.intValue()); }
getChatroomsSortedByMemberCount(limit) { return __webox.getChatroomsSortedByMemberCount(limit.intValue()); }
getGroupsByMemberCountRange(minCount, maxCount, limit) { return __webox.getGroupsByMemberCountRange(minCount.intValue(), maxCount.intValue(), limit.intValue()); }
getContactsByType(type, limit) { return __webox.getContactsByType(type.intValue(), limit.intValue()); }
countContactsByType(type) { return __webox.countContactsByType(type.intValue()); }
getLabelMembersInfo(labelId, limit) { return __webox.getLabelMembersInfo(labelId.intValue(), limit.intValue()); }
getFriendsByCommonGroupCount(limit) { return __webox.getFriendsByCommonGroupCount(limit.intValue()); }
getGroupMembersRankedByMsgCount(roomId, limit) { return __webox.getGroupMembersRankedByMsgCount(roomId, limit.intValue()); }
getConversationUnreadCount(talker) { return __webox.getConversationUnreadCount(talker); }
getConversationTime(talker) { return __webox.getConversationTime(talker); }
getConversationAttrFlag(talker) { return __webox.getConversationAttrFlag(talker); }
getConversationMap(talker) { return __webox.getConversationMap(talker); }
countUnreadGroupConversations() { return __webox.countUnreadGroupConversations(); }
countUnreadPrivateConversations() { return __webox.countUnreadPrivateConversations(); }
countUnreadOfficialConversations() { return __webox.countUnreadOfficialConversations(); }
getTotalGroupUnread() { return __webox.getTotalGroupUnread(); }
getTotalPrivateUnread() { return __webox.getTotalPrivateUnread(); }
getUnreadTalkers(limit) { return __webox.getUnreadTalkers(limit.intValue()); }
getConversationListByKind(kind, limit) { return __webox.getConversationListByKind(kind, limit.intValue()); }
getUnreadConversationMaps(limit) { return __webox.getUnreadConversationMaps(limit.intValue()); }
getViewRight(view) { return __webox.getViewRight(view); }
getViewBottom(view) { return __webox.getViewBottom(view); }
getViewPivotX(view) { return __webox.getViewPivotX(view); }
getViewPivotY(view) { return __webox.getViewPivotY(view); }
setViewPivot(view, x, y) { return __webox.setViewPivot(view, x.floatValue(), y.floatValue()); }
getViewTranslationX(view) { return __webox.getViewTranslationX(view); }
getViewTranslationY(view) { return __webox.getViewTranslationY(view); }
getViewScaleX(view) { return __webox.getViewScaleX(view); }
getViewScaleY(view) { return __webox.getViewScaleY(view); }
getViewRotationXValue(view) { return __webox.getViewRotationXValue(view); }
setViewRotationXValue(view, deg) { return __webox.setViewRotationXValue(view, deg.floatValue()); }
getViewRotationYValue(view) { return __webox.getViewRotationYValue(view); }
setViewRotationYValue(view, deg) { return __webox.setViewRotationYValue(view, deg.floatValue()); }
getViewElevationPx(view) { return __webox.getViewElevationPx(view); }
isViewClickable(view) { return __webox.isViewClickable(view); }
isViewLongClickable(view) { return __webox.isViewLongClickable(view); }
setViewLongClickable(view, value) { return __webox.setViewLongClickable(view, value); }
getHintTextColor(view) { return __webox.getHintTextColor(view); }
setHintTextColor(view, color) { return __webox.setHintTextColor(view, color.intValue()); }
setProgressIndeterminate(view, value) { return __webox.setProgressIndeterminate(view, value); }
isProgressIndeterminate(view) { return __webox.isProgressIndeterminate(view); }
setProgressMaxValue(view, max) { return __webox.setProgressMaxValue(view, max.intValue()); }
getSecondaryProgress(view) { return __webox.getSecondaryProgress(view); }
setSecondaryProgress(view, value) { return __webox.setSecondaryProgress(view, value.intValue()); }
getImageAlphaValue(view) { return __webox.getImageAlphaValue(view); }
setImageAlphaValue(view, alpha) { return __webox.setImageAlphaValue(view, alpha.intValue()); }
getChildViews(view) { return __webox.getChildViews(view); }
findViewsByText(view, text) { return __webox.findViewsByText(view, text); }
getActivityTitleText(activity) { return __webox.getActivityTitleText(activity); }
isActivityFinishingState(activity) { return __webox.isActivityFinishingState(activity); }
isActivityDestroyedState(activity) { return __webox.isActivityDestroyedState(activity); }
getTextScaleXValue(view) { return __webox.getTextScaleXValue(view); }
setTextScaleXValue(view, scale) { return __webox.setTextScaleXValue(view, scale.floatValue()); }
getTextLineSpacingMult(view) { return __webox.getTextLineSpacingMult(view); }
getEditImeOptions(view) { return __webox.getEditImeOptions(view); }
setEditImeOptions(view, options) { return __webox.setEditImeOptions(view, options.intValue()); }
createTextView(text) { return __webox.createTextView(text); }
createButton(text) { return __webox.createButton(text); }
createEditText(hint) { return __webox.createEditText(hint); }
createImageView() { return __webox.createImageView(); }
createCheckBox(text) { return __webox.createCheckBox(text); }
createSwitchView(text) { return __webox.createSwitchView(text); }
createRadioButton(text) { return __webox.createRadioButton(text); }
createToggleButton(text) { return __webox.createToggleButton(text); }
createSeekBar() { return __webox.createSeekBar(); }
createProgressBar() { return __webox.createProgressBar(); }
createRatingBar() { return __webox.createRatingBar(); }
createSpinner() { return __webox.createSpinner(); }
createListView() { return __webox.createListView(); }
createGridView() { return __webox.createGridView(); }
createScrollView() { return __webox.createScrollView(); }
createHorizontalScrollView() { return __webox.createHorizontalScrollView(); }
createLinearLayout(vertical) { return __webox.createLinearLayout(vertical); }
createFrameLayout() { return __webox.createFrameLayout(); }
createRelativeLayout() { return __webox.createRelativeLayout(); }
createRadioGroup() { return __webox.createRadioGroup(); }
createSpaceView(widthDp, heightDp) { return __webox.createSpaceView(widthDp.intValue(), heightDp.intValue()); }
createDividerView(color, heightDp) { return __webox.createDividerView(color.intValue(), heightDp.intValue()); }
createBadgeView(text) { return __webox.createBadgeView(text); }
createRedDotView() { return __webox.createRedDotView(); }
createWebView() { return __webox.createWebView(); }
setSpinnerItems(view, items) { return __webox.setSpinnerItems(view, items); }
getSpinnerSelectedIndex(view) { return __webox.getSpinnerSelectedIndex(view); }
setSpinnerSelection(view, index) { return __webox.setSpinnerSelection(view, index.intValue()); }
setListViewItems(view, items) { return __webox.setListViewItems(view, items); }
setGridViewItems(view, items) { return __webox.setGridViewItems(view, items); }
loadWebViewUrl(view, url) { return __webox.loadWebViewUrl(view, url); }
loadWebViewHtml(view, html) { return __webox.loadWebViewHtml(view, html); }
webViewGoBack(view) { return __webox.webViewGoBack(view); }
webViewCanGoBack(view) { return __webox.webViewCanGoBack(view); }
webViewReload(view) { return __webox.webViewReload(view); }
setWebViewJsEnabled(view, enabled) { return __webox.setWebViewJsEnabled(view, enabled); }
getWebViewCurrentUrl(view) { return __webox.getWebViewCurrentUrl(view); }
getWebViewPageTitle(view) { return __webox.getWebViewPageTitle(view); }
setViewLayoutGravity(view, gravity) { return __webox.setViewLayoutGravity(view, gravity.intValue()); }
setViewLayoutGravityName(view, name) { return __webox.setViewLayoutGravityName(view, name); }
addRelativeLayoutRule(view, verb, subjectId) { return __webox.addRelativeLayoutRule(view, verb, subjectId.intValue()); }
getGravityValue(name) { return __webox.getGravityValue(name); }
getRelativeRuleValue(name) { return __webox.getRelativeRuleValue(name); }
setTextCompoundDrawableFile(view, side, path) { return __webox.setTextCompoundDrawableFile(view, side, path); }
setTextShadow(view, radiusDp, dxDp, dyDp, color) { return __webox.setTextShadow(view, radiusDp.floatValue(), dxDp.floatValue(), dyDp.floatValue(), color.intValue()); }
setViewTextColorRange(view, start, end, color) { return __webox.setViewTextColorRange(view, start.intValue(), end.intValue(), color.intValue()); }
appendStyledText(view, text, color, bold) { return __webox.appendStyledText(view, text, color.intValue(), bold); }
createTitleBarView(title) { return __webox.createTitleBarView(title); }
createSettingRowView(title, subtitle) { return __webox.createSettingRowView(title, subtitle); }
createSwitchRowView(title, checked) { return __webox.createSwitchRowView(title, checked); }
createSectionHeaderView(text) { return __webox.createSectionHeaderView(text); }
getRowSwitchView(row) { return __webox.getRowSwitchView(row); }
setImageFromUrl(view, url) { return __webox.setImageFromUrl(view, url); }
setImageFromBase64(view, base64) { return __webox.setImageFromBase64(view, base64); }
setImagePlaceholderColor(view, color) { return __webox.setImagePlaceholderColor(view, color.intValue()); }
getFriendSummary(wxid) { return __webox.getFriendSummary(wxid); }
getGroupSummary(roomId) { return __webox.getGroupSummary(roomId); }
getSnsSummary(snsId) { return __webox.getSnsSummary(Long.parseLong(String.valueOf(snsId))); }
getTalkerSummary(talker) { return __webox.getTalkerSummary(talker); }
getSelfSummary() { return __webox.getSelfSummary(); }
longClickListener(method) { return __webox.longClickListener(method); }
touchListener(method) { return __webox.touchListener(method); }
keyListener(method) { return __webox.keyListener(method); }
focusChangeListener(method) { return __webox.focusChangeListener(method); }
textChangeListener(method) { return __webox.textChangeListener(method); }
textChangeListenerFor(view, method) { return __webox.textChangeListenerFor(view, method); }
checkedChangeListener(method) { return __webox.checkedChangeListener(method); }
seekBarChangeListener(method) { return __webox.seekBarChangeListener(method); }
itemClickListener(method) { return __webox.itemClickListener(method); }
itemLongClickListener(method) { return __webox.itemLongClickListener(method); }
scrollChangeListener(method) { return __webox.scrollChangeListener(method); }
showListDialog(title, items, method) { return __webox.showListDialog(title, items, method); }
showSingleChoiceDialog(title, items, checkedIndex, method) { return __webox.showSingleChoiceDialog(title, items, checkedIndex.intValue(), method); }
showMultiChoiceDialog(title, items, method) { return __webox.showMultiChoiceDialog(title, items, method); }
showSeekBarDialog(title, max, initial, method) { return __webox.showSeekBarDialog(title, max.intValue(), initial.intValue(), method); }
showProgressDialog(title, message) { return __webox.showProgressDialog(title, message); }
updateProgressDialog(id, progress, message) { return __webox.updateProgressDialog(id.intValue(), progress.intValue(), message); }
dismissProgressDialog(id) { return __webox.dismissProgressDialog(id.intValue()); }
showDatePickerDialog(year, month, day, method) { return __webox.showDatePickerDialog(year.intValue(), month.intValue(), day.intValue(), method); }
showTimePickerDialog(hour, minute, method) { return __webox.showTimePickerDialog(hour.intValue(), minute.intValue(), method); }
showCustomViewDialog(title, view, okMethod, cancelMethod) { return __webox.showCustomViewDialog(title, view, okMethod, cancelMethod); }
showBottomListDialog(title, items, method) { return __webox.showBottomListDialog(title, items, method); }
showPopupMenu(anchor, items, method) { return __webox.showPopupMenu(anchor, items, method); }
showListPopup(anchor, items, method) { return __webox.showListPopup(anchor, items, method); }
postDelayedTask(delayMs, method) { return __webox.postDelayedTask(Long.parseLong(String.valueOf(delayMs)), method); }
postIntervalTask(periodMs, method) { return __webox.postIntervalTask(Long.parseLong(String.valueOf(periodMs)), method); }
cancelTask(id) { return __webox.cancelTask(id.intValue()); }
cancelAllTasks() { return __webox.cancelAllTasks(); }
getActiveTaskCount() { return __webox.getActiveTaskCount(); }
runOnUiThreadMethod(method) { return __webox.runOnUiThreadMethod(method); }
registerService(name, method) { return __webox.registerService(name, method); }
unregisterService(name) { return __webox.unregisterService(name); }
hasService(targetPluginId, name) { return __webox.hasService(targetPluginId, name); }
getServiceNames(targetPluginId) { return __webox.getServiceNames(targetPluginId); }
callService(targetPluginId, name, argText) { return __webox.callService(targetPluginId, name, argText); }
listPluginFiles() { return __webox.listPluginFiles(); }
pluginFileExists(name) { return __webox.pluginFileExists(name); }
getPluginFileSize(name) { return __webox.getPluginFileSize(name); }
getPluginFileModified(name) { return __webox.getPluginFileModified(name); }
deletePluginFile(name) { return __webox.deletePluginFile(name); }
getPluginDirSizeBytes() { return __webox.getPluginDirSizeBytes(); }
getConfigKeys() { return __webox.getConfigKeys(); }
getConfigMap() { return __webox.getConfigMap(); }
hasConfigKey(key) { return __webox.hasConfigKey(key); }
removeConfigKey(key) { return __webox.removeConfigKey(key); }
clearConfig() { return __webox.clearConfig(); }
getRecentHostLogs(count) { return __webox.getRecentHostLogs(count.intValue()); }
getHostLogCount() { return __webox.getHostLogCount(); }
getClipboardHistory(count) { return __webox.getClipboardHistory(count.intValue()); }
clearClipboardHistory() { return __webox.clearClipboardHistory(); }
watchPluginDir(method) { return __webox.watchPluginDir(method); }
unwatchPluginDir(id) { return __webox.unwatchPluginDir(id.intValue()); }
getObjectFieldNames(obj) { return __webox.getObjectFieldNames(obj); }
getClassMethodNames(className) { return __webox.getClassMethodNames(className); }
getStaticFieldValue(className, field) { return __webox.getStaticFieldValue(className, field); }
setStaticFieldValue(className, field, value) { return __webox.setStaticFieldValue(className, field, value); }
invokeStaticMethodByName(className, method, argText) { return __webox.invokeStaticMethodByName(className, method, argText); }
getObjectClassName(obj) { return __webox.getObjectClassName(obj); }
isObjectInstanceOf(obj, className) { return __webox.isObjectInstanceOf(obj, className); }
getSuperclassName(className) { return __webox.getSuperclassName(className); }
httpPostJson(url, jsonText, method) { return __webox.httpPostJson(url, jsonText, method); }
httpGetBlocking(url, timeoutMs) { return __webox.httpGetBlocking(url, Long.parseLong(String.valueOf(timeoutMs))); }
httpPostJsonBlocking(url, jsonText, timeoutMs) { return __webox.httpPostJsonBlocking(url, jsonText, Long.parseLong(String.valueOf(timeoutMs))); }
setLongClick(view, method) { view.setOnLongClickListener(__webox.longClickListener(method)); }
setTouch(view, method) { view.setOnTouchListener(__webox.touchListener(method)); }
setKey(view, method) { view.setOnKeyListener(__webox.keyListener(method)); }
setFocusChange(view, method) { view.setOnFocusChangeListener(__webox.focusChangeListener(method)); }
setTextChange(view, method) { view.addTextChangedListener(__webox.textChangeListenerFor(view, method)); }
setCheckedChange(view, method) { view.setOnCheckedChangeListener(__webox.checkedChangeListener(method)); }
setItemClick(view, method) { view.setOnItemClickListener(__webox.itemClickListener(method)); }
setItemLongClick(view, method) { view.setOnItemLongClickListener(__webox.itemLongClickListener(method)); }
setScrollChange(view, method) { view.setOnScrollListener(__webox.scrollChangeListener(method)); }
prepareChatTheme(themeDir) { return __webox.prepareChatTheme(themeDir); }
isChatThemeReady() { return __webox.isChatThemeReady(); }
getChatThemeName() { return __webox.getChatThemeName(); }
getChatThemeCacheHit() { return __webox.getChatThemeCacheHit(); }
clearChatThemeCache() { return __webox.clearChatThemeCache(); }
findChatBubbleView(itemView, bean) { return __webox.findChatBubbleView(itemView, bean); }
findChatBubbleTextView(itemView, bean) { return __webox.findChatBubbleTextView(itemView, bean); }
getChatItemSide(bean) { return __webox.getChatItemSide(bean); }
getChatItemKind(bean) { return __webox.getChatItemKind(bean); }
applyChatBubbleTheme(itemView, bean) { return __webox.applyChatBubbleTheme(itemView, bean); }
applyChatBackgroundTheme(itemView) { return __webox.applyChatBackgroundTheme(itemView); }
getChatThemeTextColor(isSelf) { return __webox.getChatThemeTextColor(isSelf); }
""".trimIndent()
}

/** 菜单种类标识(菜单收集会话与 add* 登记的对应关系)。 */
const val MENU_KIND_CHAT = 1
const val MENU_KIND_HOME = 2
const val MENU_KIND_CONVERSATION = 3

/** 一次菜单构建中,某插件经 add*MenuItem 登记的一个菜单项(action 为脚本回调对象,点击时才经 PluginHost.dispatchMenuClick 调用)。 */
class CollectedMenuItem(
    val pluginId: String,
    val title: String,
    val icon: String?,
    val action: Any?
)

/**
 * 菜单收集会话:PluginHost 分发 onCreate* 回调期间挂在该插件的
 * ApiBridge 上,add*MenuItem 只在会话内登记;分发结束即摘除。
 * items 只在分发线程(持 dispatchLock)内读写,无需并发容器。
 */
class MenuCollectSession(val kind: Int) {
    val items: MutableList<CollectedMenuItem> = ArrayList()
}
