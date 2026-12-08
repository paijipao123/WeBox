package simple.hook.webox.plugin

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import bsh.Interpreter
import dalvik.system.InMemoryDexClassLoader
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import me.hd.wauxv.data.bean.MsgInfoBean
import me.hd.wauxv.data.bean.info.ContactLabelBean
import me.hd.wauxv.data.bean.info.FriendInfo
import me.hd.wauxv.data.bean.info.GroupInfo
import org.json.JSONObject
import simple.hook.webox.core.CurrentConversation
import simple.hook.webox.core.DexResolver
import simple.hook.webox.core.Logger
import simple.hook.webox.core.Reflect
import simple.hook.webox.core.SelfInfo
import simple.hook.webox.core.WeChatContacts
import simple.hook.webox.core.WeChatConversationState
import simple.hook.webox.core.WeChatMsgQuery
import simple.hook.webox.core.WeChatOpenDb
import simple.hook.webox.core.WeChatRedPacket
import simple.hook.webox.core.WeChatToolExt
import simple.hook.webox.core.WeChatSnsGuard
import simple.hook.webox.core.WeChatSnsMedia
import simple.hook.webox.core.WeChatSnsQuery
import simple.hook.webox.core.WeChatSystemExt
import simple.hook.webox.core.WeChatExtraSender
import simple.hook.webox.core.WeChatMediaSender
import simple.hook.webox.core.WeChatSender
import simple.hook.webox.core.WeChatSnsSender
import simple.hook.webox.core.WeChatConversationExt
import simple.hook.webox.core.WeChatContactExt
import simple.hook.webox.core.WeChatDeviceInfo
import simple.hook.webox.core.WeChatHostExt
import simple.hook.webox.core.WeChatMsgFields
import simple.hook.webox.core.WeChatMsgStats
import simple.hook.webox.core.WeChatSnsExt
import simple.hook.webox.core.WeChatToolExt2
import simple.hook.webox.core.WeChatEventExt
import simple.hook.webox.core.WeChatMsgCombo
import simple.hook.webox.core.WeChatMsgParse
import simple.hook.webox.core.WeChatSnsCombo
import simple.hook.webox.core.WeChatChatTheme
import simple.hook.webox.core.WeChatUiBuild
import simple.hook.webox.core.WeChatUiTools
import simple.hook.webox.core.WeChatUiExt
import simple.hook.webox.core.WeChatUiHooks
import simple.hook.webox.core.WeChatVoiceSender
import simple.hook.webox.core.WeChatXmlMsgSender
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.ByteBuffer

/**
 * 生态全局 API 的宿主实现(桥对象)。
 *
 * 插件解释器启动时先执行一段 prelude 脚本(见 PluginHost.PRELUDE),把 生态的全局函数
 * (log/toast/sendText/...)定义为对本桥的转发,脚本即可按 生态文档的方式调用。
 *
 * 已实现范围见项目 README 的「API 兼容清单」。
 */
class ApiBridge(
    val pluginId: String,
    private val pluginDir: File,
    private val config: PluginConfig,
    private val hostLoader: ClassLoader,
    private val resolver: DexResolver?,
    private val interpreterProvider: () -> Interpreter?,
    private val onHookRegistered: (HookHandle) -> Unit,
    private val onAddClassLoader: (ClassLoader) -> Unit = {}
) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun app(): android.app.Application? = DexResolver.hostApp()

    // ===== 日志 / 提示 / 通知 =====

    fun log(msg: Any?) {
        Logger.i("[$pluginId] ${msg?.toString() ?: "null"}")
    }

    fun toast(text: String) {
        mainHandler.post {
            runCatching {
                app()?.let { Toast.makeText(it, "[$pluginId] $text", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun notify(title: String, text: String) {
        runCatching {
            val ctx = app() ?: return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "webox_plugin_$pluginId"
            nm.createNotificationChannel(
                NotificationChannel(channelId, "WeBox 插件 $pluginId", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val notification = android.app.Notification.Builder(ctx, channelId)
                .setContentTitle("[$pluginId] $title")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .build()
            nm.notify(channelId.hashCode(), notification)
        }
    }

    fun delay(millis: Long, action: Runnable) {
        mainHandler.postDelayed({ runCatching { action.run() } }, millis)
    }

    /**
     * 给插件 UI 用的 Java 侧点击监听器:点击时经 PluginHost 健康路径回调
     * 插件的指定方法(void m(View))。脚本对象转接口在 Android 的 Proxy
     * 分发下 interpreter 为 null、方法内赋值即 NPE 闪退,故设点击必须走这里
     * (PRELUDE 的 setClick(view, "methodName"))。
     */
    fun clickListener(method: String): android.view.View.OnClickListener =
        android.view.View.OnClickListener { v ->
            runCatching {
                // 约定优先:处理函数带 View 参数 onX(View v);没命中
                // 再回退无参 onX()——两种签名都认,免得插件作者写错
                // 形参时点击静默没反应(2026-11-29 真机实证:跳转
                // 按钮写的无参版,宿主按 View 签名找方法找不到,
                // 点了跟没点一样,日志里还什么都不留)。
                // 三态版:带参版存在但执行抛异常(2)时不能再试无参版,
                // 否则插件同时定义两种签名时副作用会被执行两遍
                val st = PluginHost.invokePluginMethodStrict(
                    pluginId, method, arrayOf(v), arrayOf(android.view.View::class.java)
                )
                if (st == 0) {
                    PluginHost.invokePluginMethodStrict(
                        pluginId, method, emptyArray(), emptyArray()
                    )
                }
            }.onFailure { Logger.e("[$pluginId] clickListener $method 失败", it) }
        }

    fun getTopActivity(): Activity? {
        // 宿主 UI 锚点优先:平板双栏下 ActivityThread 扫到的"顶层"
        // 可能是左栏的 Activity,插件面板会开错栏(2026-11-29 真机
        // 实证)。插件管理弹窗打开期间,宿主把自己的 Activity 记
        // 在 PluginHost 上,面板就开在管理弹窗所在的窗口里。
        PluginHost.uiHostActivity()?.let { return it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
                .getMethod("currentActivityThread").invoke(null) ?: return null
            @Suppress("UNCHECKED_CAST")
            val activities = Reflect.getField(at, "mActivities") as? Map<Any, Any> ?: return null
            for (record in activities.values) {
                val paused = Reflect.getField(record, "paused") as? Boolean ?: true
                if (!paused) {
                    return Reflect.getField(record, "activity") as? Activity
                }
            }
            null
        }.getOrNull()
    }

    // ===== 脚本加载 =====

    fun eval(code: String): Any? {
        val interp = interpreterProvider() ?: return null
        return runCatching {
            DialectPreprocessor.evalCompat(interp, code, "$pluginId/eval")
        }.getOrElse {
            Logger.e("[$pluginId] eval 失败", it)
            null
        }
    }

    /** loadJava:相对路径以 pluginDir 为基准(同 生态文档)。源码同样过方言预处理器。 */
    fun loadJava(path: String) {
        val interp = interpreterProvider() ?: return
        // 第十五批:统一走 pluginFile() 做 canonical 越界校验,只许加载
        // 插件自己目录内的文件(旧实现绝对路径可指向任意位置)。
        val file = pluginFile(path) ?: return
        if (!file.exists()) {
            Logger.w("[$pluginId] loadJava 文件不存在: ${file.absolutePath}")
            return
        }
        runCatching {
            DialectPreprocessor.evalCompat(interp, file.readText(), "$pluginId/${file.name}")
        }.onFailure { Logger.e("[$pluginId] loadJava 失败: ${file.name}", it) }
    }

    fun loadJar(path: String) {
        val file = pluginFile(path) ?: return
        runCatching {
            val loader = URLClassLoader(arrayOf(file.toURI().toURL()), hostLoader)
            onAddClassLoader(loader)
        }.onFailure { Logger.e("[$pluginId] loadJar 失败", it) }
    }

    fun loadDex(path: String) {
        val file = pluginFile(path) ?: return
        runCatching {
            val loader = InMemoryDexClassLoader(ByteBuffer.wrap(file.readBytes()), hostLoader)
            onAddClassLoader(loader)
        }.onFailure { Logger.e("[$pluginId] loadDex 失败", it) }
    }

    fun reloadPlugin(): Boolean {
        // PluginHost.reloadPlugin 内部只把重载提交到专用加载线程,不阻塞调用方
        return runCatching { PluginHost.reloadPlugin(pluginId) }.getOrDefault(false)
    }

    // ===== 配置(PluginConfigMethod) =====

    fun getString(key: String, def: String): String = config.getString(key, def)

    // 第十四批:put 落盘成功后给本插件分发 onConfigChange(key)(纯追加通知,
    // 不改变既有读写语义;分发失败绝不影响写入结果)。落盘失败时
    // PluginConfig 已记 error,此处不再通知,避免"报了变更却没存下"。
    private fun notifyConfigChanged(key: String) {
        runCatching { PluginHost.dispatchConfigChange(pluginId, key) }
    }

    fun putString(key: String, value: String) {
        if (config.putString(key, value)) notifyConfigChanged(key)
    }

    fun getStringSet(key: String, def: Set<String>): Set<String> = config.getStringSet(key, def)
    fun putStringSet(key: String, value: Set<String>) {
        if (config.putStringSet(key, value)) notifyConfigChanged(key)
    }

    fun getBoolean(key: String, def: Boolean): Boolean = config.getBoolean(key, def)
    fun putBoolean(key: String, value: Boolean) {
        if (config.putBoolean(key, value)) notifyConfigChanged(key)
    }

    fun getInt(key: String, def: Int): Int = config.getInt(key, def)
    fun putInt(key: String, value: Int) {
        if (config.putInt(key, value)) notifyConfigChanged(key)
    }

    fun getFloat(key: String, def: Float): Float = config.getFloat(key, def)
    fun putFloat(key: String, value: Float) {
        if (config.putFloat(key, value)) notifyConfigChanged(key)
    }

    fun getLong(key: String, def: Long): Long = config.getLong(key, def)
    fun putLong(key: String, value: Long) {
        if (config.putLong(key, value)) notifyConfigChanged(key)
    }

    // ===== 插件目录文件(第九批:只许插件读写自己目录内) =====

    /** getPluginDir():本插件目录的绝对路径。 */
    /**
     * 打开本插件自己的整页界面(onCreatePage 定义的那个)。
     * 双模式约定:小插件只写 openSettings 小面板;大插件写
     * onCreatePage 整页;两者都写时点「设置」先开小面板,面板里
     * 调本函数跳整页(调用前先关掉自己的面板弹窗,窗口层级在
     * 整页之上会盖住它)。
     */
    fun openMyPage(): Boolean = PluginHost.openPluginPage(pluginId)

    fun getPluginDir(): String = pluginDir.absolutePath

    /**
     * 在插件目录内解析相对路径并做越界校验:canonical 后必须落在插件
     * 目录内(../ 逃逸、指向外部的绝对路径一律拒绝并打日志)。
     */
    private fun pluginFile(name: String): File? {
        if (name.isBlank()) return null
        val base = runCatching { pluginDir.canonicalFile }.getOrNull() ?: return null
        val target = runCatching { File(base, name).canonicalFile }.getOrNull() ?: return null
        if (target != base && !target.path.startsWith(base.path + File.separator)) {
            Logger.w("[$pluginId] 插件文件路径越界,拒绝: $name")
            return null
        }
        return target
    }

    /** readPluginFile(name):读插件自己目录内的文本文件(UTF-8);不存在/越界返回空串。 */
    fun readPluginFile(name: String): String {
        val f = pluginFile(name) ?: return ""
        if (!f.isFile) return ""
        return runCatching { f.readText(Charsets.UTF_8) }.getOrElse {
            Logger.w("[$pluginId] readPluginFile 失败 name=$name: $it")
            ""
        }
    }

    /** writePluginFile(name, text):写插件自己目录内的文本文件(UTF-8,父目录自动建);越界/失败返回 false。 */
    fun writePluginFile(name: String, text: String): Boolean {
        val f = pluginFile(name) ?: return false
        return runCatching {
            f.parentFile?.mkdirs()
            f.writeText(text, Charsets.UTF_8)
            true
        }.getOrElse {
            Logger.w("[$pluginId] writePluginFile 失败 name=$name: $it")
            false
        }
    }

    // ===== 消息(PluginMsgMethod 子集) =====

    /**
     * sendText:经宿主 WeChatSender(NetSceneSendMsg + NetSceneQueue)发送。
     * 异步提交:返回 true 表示已提交到宿主发送线程,构造场景与入队在后台
     * 完成,成败看日志(生态文档本就是 void/回调形态,语义兼容)。
     */
    fun sendText(talker: String, content: String): Boolean {
        return WeChatSender.sendText(talker, content)
    }

    /**
     * insertSystemMsg:生态文档的 createTime 传毫秒(System.currentTimeMillis()),
     * 微信 message 表的 createTime 本就是毫秒,原样往下传。旧实现误换算成秒,
     * 消息被排到聊天记录最顶端,表现为插入了却看不见。
     * 与 sendText 一样异步提交:返回 1 表示已提交到宿主发送线程(入库在
     * 后台完成,成败看日志),0 表示参数非法未提交(生态返回插入后的
     * msgId,宿主用 1/0 表示已提交/未提交)。
     */
    fun insertSystemMsg(talker: String, content: String, createTimeMs: Long): Long {
        return if (WeChatSender.insertSystemMsg(talker, content, createTimeMs)) 1L else 0L
    }

    /**
     * sendImage:经 ImgUpload 特性服务发送本地图片(见 WeChatMediaSender)。
     * 异步提交:返回 true 表示已提交(参数/文件/定位的同步校验已过),
     * 实际发送成败看日志。
     */
    fun sendImage(talker: String, sendPath: String): Boolean {
        return WeChatMediaSender.sendImage(talker, sendPath)
    }

    /**
     * sendImage(talker, path, msgId):生态语义为图片引用发送。宿主暂无图片
     * 引用的实证通道,降级为普通图片发送(图片本身可达,引用关系缺失)并打日志。
     */
    fun sendImage(talker: String, sendPath: String, msgId: Long): Boolean {
        if (msgId > 0) {
            Logger.w("[$pluginId] sendImage 引用图暂不支持引用关系,按普通图片发送 msgId=$msgId")
        }
        return WeChatMediaSender.sendImage(talker, sendPath)
    }

    /** sendImage(talker, path, appId):appId 暂未透传,降级普通图片发送并打日志。 */
    fun sendImageWithAppId(talker: String, sendPath: String, appId: String): Boolean {
        if (appId.isNotEmpty()) {
            Logger.w("[$pluginId] sendImage appId 暂未透传,按普通图片发送 appId=$appId")
        }
        return WeChatMediaSender.sendImage(talker, sendPath)
    }

    /**
     * sendVideo:经微信 ImportMultiVideo 导入线程发送本地视频。
     * 异步提交语义同 sendImage。
     */
    fun sendVideo(talker: String, sendPath: String): Boolean {
        return WeChatMediaSender.sendVideo(talker, sendPath)
    }

    /**
     * sendQuoteMsg:原生引用文本(生态签名 (talker, content, msgId))。
     * 异步提交语义同 sendImage(查被引用消息在后台线程做)。
     */
    fun sendQuoteMsg(talker: String, content: String, msgId: Long): Boolean {
        return WeChatMediaSender.sendQuoteMsg(talker, content, msgId)
    }

    /**
     * revokeMsg:按本地 msgId 撤回自己发出的消息。
     * 异步提交语义同 sendImage(查消息+入队在后台线程做)。
     */
    fun revokeMsg(msgId: Long): Boolean {
        return WeChatMediaSender.revokeMsg(msgId)
    }

    /**
     * sendEmoji:经 EmojiMgrImpl 特性服务发送本地表情文件(见 WeChatVoiceSender)。
     * 异步提交:返回 true 表示已提交,实际发送成败看日志。
     */
    fun sendEmoji(talker: String, sendPath: String): Boolean {
        return WeChatVoiceSender.sendEmoji(talker, sendPath)
    }

    /** sendEmoji(talker, path, msgId):生态语义为表情引用,宿主降级普通表情发送并打日志。 */
    fun sendEmoji(talker: String, sendPath: String, msgId: Long): Boolean {
        return WeChatVoiceSender.sendEmoji(talker, sendPath, msgId)
    }

    /**
     * sendVoice:经 VoiceLogic + SceneVoiceService 发送本地语音文件
     * (silk/amr,见 WeChatVoiceSender)。无时长重载按 0 传入。
     * 异步提交语义同 sendEmoji。
     */
    fun sendVoice(talker: String, sendPath: String): Boolean {
        return WeChatVoiceSender.sendVoice(talker, sendPath)
    }

    /** sendVoice(talker, path, duration):duration 单位秒(生态文档)。 */
    fun sendVoice(talker: String, sendPath: String, duration: Int): Boolean {
        return WeChatVoiceSender.sendVoice(talker, sendPath, duration)
    }

    // ===== 第三批:位置 / 名片 / 拍一拍 / 媒体与分享(PluginMsgMethod + PluginMediaMsgMethod) =====

    /**
     * sendLocation 六参形态(生态文档):poiName 地点名、label 描述、
     * x 经度、y 纬度、scale 缩放级别(均字符串)。实现见 WeChatExtraSender
     * (JSON 走 NetSceneSendMsg 通道,同 WeKit)。坐标非法/talker 空同步
     * 返回 false,其余返回 true 表示已提交。
     */
    fun sendLocation(
        talker: String, poiName: String, label: String,
        x: String, y: String, scale: String
    ): Boolean {
        return WeChatExtraSender.sendLocation(talker, poiName, label, x, y, scale)
    }

    /** sendLocation 的 JSONObject 形态(生态文档):键 poiName/label/x/y/scale。 */
    fun sendLocationJson(talker: String, jsonObj: org.json.JSONObject): Boolean {
        return WeChatExtraSender.sendLocation(talker, jsonObj)
    }

    /**
     * sendShareCard(talker, wxid):分享联系人名片。异步提交语义同
     * sendText(显示名查库与组装在发送线程做)。
     */
    fun sendShareCard(talker: String, wxid: String): Boolean {
        return WeChatExtraSender.sendShareCard(talker, wxid)
    }

    /** sendPat(talker, pattedUser):拍一拍。异步提交语义同 sendText。 */
    fun sendPat(talker: String, pattedUser: String): Boolean {
        return WeChatExtraSender.sendPat(talker, pattedUser)
    }

    /**
     * sendMediaMsg(talker, mediaMessage, appId):mediaMessage 须为宿主
     * opensdk 的 WXMediaMessage(插件用 WXWebpageObject 等组装)。
     * 类名不符同步返回 false。
     */
    fun sendMediaMsg(talker: String, mediaMessage: Any?, appId: String?): Boolean {
        return WeChatExtraSender.sendMediaMsg(talker, mediaMessage, appId)
    }

    /** shareFile(talker, title, filePath, appId):分享本地文件。文件不存在同步返回 false。 */
    fun shareFile(talker: String, title: String, filePath: String, appId: String?): Boolean {
        return WeChatExtraSender.shareFile(talker, title, filePath, appId)
    }

    /** shareWebpage(talker, title, description, webpageUrl, thumbData, appId)。 */
    fun shareWebpage(
        talker: String, title: String, description: String,
        webpageUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareWebpage(
            talker, title, description, webpageUrl, thumbData, appId
        )
    }

    /** shareVideo(talker, title, description, videoUrl, thumbData, appId)。 */
    fun shareVideo(
        talker: String, title: String, description: String,
        videoUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareVideo(
            talker, title, description, videoUrl, thumbData, appId
        )
    }

    /** shareText(talker, text, appId)。 */
    fun shareText(talker: String, text: String, appId: String?): Boolean {
        return WeChatExtraSender.shareText(talker, text, appId)
    }

    /** shareMusic(talker, title, description, musicUrl, musicDataUrl, thumbData, appId)。 */
    fun shareMusic(
        talker: String, title: String, description: String,
        musicUrl: String, musicDataUrl: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareMusic(
            talker, title, description, musicUrl, musicDataUrl, thumbData, appId
        )
    }

    /** shareMusicVideo(talker, title, description, musicUrl, musicDataUrl, singerName, duration 秒, songLyric, thumbData, appId)。 */
    fun shareMusicVideo(
        talker: String, title: String, description: String,
        musicUrl: String, musicDataUrl: String, singerName: String,
        duration: Int, songLyric: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareMusicVideo(
            talker, title, description, musicUrl, musicDataUrl,
            singerName, duration, songLyric, thumbData, appId
        )
    }

    /** shareMiniProgram(talker, title, description, userName 小程序原始 ID, path 页面路径, thumbData, appId)。 */
    fun shareMiniProgram(
        talker: String, title: String, description: String,
        userName: String, path: String, thumbData: ByteArray?, appId: String?
    ): Boolean {
        return WeChatExtraSender.shareMiniProgram(
            talker, title, description, userName, path, thumbData, appId
        )
    }

    // ===== 联系人 / 群聊(PluginContactMethod 子集,数据走 WeChatContacts 查库) =====

    fun getFriendList(): List<FriendInfo> = WeChatContacts.getFriendList()

    fun getGroupList(): List<GroupInfo> = WeChatContacts.getGroupList()

    fun getGroupMemberList(groupWxid: String): List<String> =
        WeChatContacts.getGroupMemberList(groupWxid)

    /** getDisplayName(wxid):备注 > 昵称 > wxid(群聊为群名)。 */
    fun getDisplayName(wxid: String): String = WeChatContacts.getDisplayName(wxid)

    /** getDisplayName(wxid, roomId):群内显示名 > 备注 > 昵称 > wxid。 */
    fun getDisplayName(wxid: String, roomId: String): String =
        WeChatContacts.getDisplayName(wxid, roomId)

    /** getFriendName(wxid):综合名称,备注 > 昵称 > wxid(同 getDisplayName)。 */
    fun getFriendName(wxid: String): String = WeChatContacts.getFriendName(wxid)

    /** getFriendName(wxid, roomId):群内显示名 > 备注 > 昵称 > wxid(参数序容错见 WeChatContacts)。 */
    fun getFriendName(wxid: String, roomId: String): String =
        WeChatContacts.getFriendName(wxid, roomId)

    /** getFriendDisplayName(wxid):语料单参形态,等同 getDisplayName(wxid)。 */
    fun getFriendDisplayName(wxid: String): String =
        WeChatContacts.getFriendDisplayName(wxid)

    /** getFriendDisplayName(wxid, roomId):群内显示名 > 好友昵称 > wxid(参数序容错见 WeChatContacts)。 */
    fun getFriendDisplayName(wxid: String, roomId: String): String =
        WeChatContacts.getFriendDisplayName(wxid, roomId)

    /** getFriendNickName(wxid):好友昵称,无此好友返回空串。 */
    fun getFriendNickName(wxid: String): String = WeChatContacts.getFriendNickName(wxid)

    /** getFriendRemarkName(wxid):好友备注,没设备注返回空串。 */
    fun getFriendRemarkName(wxid: String): String = WeChatContacts.getFriendRemarkName(wxid)

    /** getGroupMemberCount(groupWxid):群成员数量,查不到返回 0。 */
    fun getGroupMemberCount(groupWxid: String): Int =
        WeChatContacts.getGroupMemberCount(groupWxid)

    /** getAvatarUrl(username):头像小图 URL(img_flag.reserved2)。 */
    fun getAvatarUrl(username: String): String = WeChatContacts.getAvatarUrl(username)

    /** getAvatarUrl(username, isBigHeadImg):大图取 img_flag.reserved1,缺失与小图互退。 */
    fun getAvatarUrl(username: String, isBigHeadImg: Boolean): String =
        WeChatContacts.getAvatarUrl(username, isBigHeadImg)

    /** getOfficialList():公众号列表(rcontact 中 gh_ 前缀),元素同 FriendInfo。 */
    fun getOfficialList(): List<FriendInfo> = WeChatContacts.getOfficialList()

    /** getContactLabelList():当前账号全部标签(ContactLabel 表)。 */
    fun getContactLabelList(): List<ContactLabelBean> = WeChatContacts.getContactLabelList()

    /** getContactByLabelId(labelId):命中该标签的联系人 wxid 列表。 */
    fun getContactByLabelId(labelId: String): List<String> =
        WeChatContacts.getContactByLabelId(labelId)

    /** getContactByLabelName(labelName):按标签名取联系人 wxid 列表。 */
    fun getContactByLabelName(labelName: String): List<String> =
        WeChatContacts.getContactByLabelName(labelName)

    /**
     * getImgFlagRaw(username):img_flag 两列的原始值(诊断用,非兼容 API)。
     * 第二批真机 getAvatarUrl 对 filehelper 返回空串,靠它区分「该用户
     * 本就无头像 URL 数据」与「宿主查询有误」,ApiSmokeTest 在用。
     */
    fun getImgFlagRaw(username: String): String = WeChatContacts.imgFlagRaw(username)

    /**
     * queryHistoryMsg(talker, startTime, isAsc, count):查 message 表历史
     * 消息(生态文档签名),返回 MsgInfoBean 列表(与 onHandleMsg 的 bean
     * 同形)。startTime 毫秒,0=不限;count 夹在 1..500。
     */
    fun queryHistoryMsg(
        talker: String, startTime: Long, isAsc: Boolean, count: Int
    ): List<MsgInfoBean> {
        return WeChatContacts.queryHistoryMsg(talker, startTime, isAsc, count)
    }

    /** verifyUser(wxid, ticket, scene):通过好友申请(生态三参形态,privacy=0)。 */
    fun verifyUser(wxid: String, ticket: String, scene: Int) {
        WeChatExtraSender.verifyUser(wxid, ticket, scene, 0)
    }

    /** verifyUser(wxid, ticket, scene, privacy):通过好友申请(生态四参形态)。 */
    fun verifyUser(wxid: String, ticket: String, scene: Int, privacy: Int) {
        WeChatExtraSender.verifyUser(wxid, ticket, scene, privacy)
    }

    // 群成员管理:PRELUDE 按第二参类型(String/List)分发到 One/List 两组
    // 桥方法,生态侧仍是同名函数。均为异步提交(构造 NetScene + 入队在
    // 发送线程),生态文档返回 void。

    fun addChatroomMemberOne(roomId: String, member: String, reason: String?) {
        WeChatExtraSender.addChatroomMember(roomId, listOf(member), reason)
    }

    fun addChatroomMemberList(roomId: String, members: List<String>, reason: String?) {
        WeChatExtraSender.addChatroomMember(roomId, members, reason)
    }

    fun inviteChatroomMemberOne(roomId: String, member: String, reason: String?) {
        WeChatExtraSender.inviteChatroomMember(roomId, listOf(member), reason)
    }

    fun inviteChatroomMemberList(roomId: String, members: List<String>, reason: String?) {
        WeChatExtraSender.inviteChatroomMember(roomId, members, reason)
    }

    fun delChatroomMemberOne(roomId: String, member: String) {
        WeChatExtraSender.delChatroomMember(roomId, listOf(member))
    }

    fun delChatroomMemberList(roomId: String, members: List<String>) {
        WeChatExtraSender.delChatroomMember(roomId, members)
    }

    /** modifyContactLabelList(username, labelName):整表替换该联系人的标签(单名形态)。 */
    fun modifyContactLabelList(username: String, labelName: String) {
        WeChatExtraSender.modifyContactLabelList(username, listOf(labelName))
    }

    /** modifyContactLabelList 的 List 形态(桥内改名,PRELUDE 按类型分发)。 */
    fun modifyContactLabelListNames(username: String, labelNames: List<String>) {
        WeChatExtraSender.modifyContactLabelList(username, labelNames)
    }

    // ===== 网络(PluginHttpMethod 子集:download) =====

    // 固定 3 线程:下载任务再多也只排队,不让线程数随任务量无界涨
    private val downloadPool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "WeBox-Download").apply { isDaemon = true }
    }

    /** download(url, path, headerMap, callback):异步下载,回调 Consumer<File>,失败传 null(生态文档形态)。 */
    fun download(url: String, path: String, headerMap: Map<*, *>?, callback: Any?) {
        downloadInternal(url, path, headerMap, 30_000L, callback)
    }

    /**
     * download(url, path, headerMap, timeout, callback):超时单位以语料为准 ——
     * 真实插件传 10000 表示毫秒;文档对 get/post 写的是秒。故小数值(<1000)
     * 按秒换算,其余按毫秒,与两边证据都不冲突。
     */
    fun download(url: String, path: String, headerMap: Map<*, *>?, timeout: Long, callback: Any?) {
        val timeoutMs = if (timeout in 1..999) timeout * 1000 else timeout
        downloadInternal(url, path, headerMap, timeoutMs, callback)
    }

    private fun downloadInternal(
        url: String,
        path: String,
        headerMap: Map<*, *>?,
        timeoutMs: Long,
        callback: Any?
    ) {
        val consumer = ScriptAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] download 回调类型不支持/适配失败: ${callback.javaClass.name}")
        }
        downloadPool.execute {
            val file = runCatching { httpDownload(url, path, headerMap, timeoutMs) }
                .getOrElse {
                    Logger.e("[$pluginId] download 失败 url=$url path=$path", it)
                    null
                }
            if (file != null) {
                Logger.i("[$pluginId] download 完成 url=$url -> ${file.absolutePath}")
            }
            if (consumer != null) {
                runCatching { consumer.accept(file) }
                    .onFailure { Logger.e("[$pluginId] download 回调执行失败", it) }
            }
        }
    }

    private fun httpDownload(
        url: String,
        path: String,
        headerMap: Map<*, *>?,
        timeoutMs: Long
    ): File {
        var target = File(path)
        if (target.isDirectory) {
            // path 给的是目录:文件名取 URL 最后一段(同 生态文档说明)
            val name = url.substringAfterLast('/').substringBefore('?')
                .ifEmpty { "download.bin" }
            target = File(target, name)
        }
        target.parentFile?.mkdirs()
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            val t = timeoutMs.coerceIn(1_000L, 600_000L).toInt()
            conn.connectTimeout = t
            conn.readTimeout = t
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) WeBox")
            headerMap?.forEach { (k, v) ->
                if (k != null && v != null) conn.setRequestProperty(k.toString(), v.toString())
            }
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            conn.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } finally {
            conn.disconnect()
        }
        return target
    }

    // ===== 网络(PluginHttpMethod:get / post,第三批) =====

    /** get(url, headerMap, callback):异步 GET,回调 Consumer<String>,失败传 null(生态文档形态)。 */
    fun httpGet(url: String, headerMap: Map<*, *>?, callback: Any?) {
        httpRequest("GET", url, null, headerMap, 30_000L, callback)
    }

    /** get(url, headerMap, timeout, callback):timeout 口径同 download 的启发式(见 httpRequest)。 */
    fun httpGet(url: String, headerMap: Map<*, *>?, timeout: Long, callback: Any?) {
        httpRequest("GET", url, null, headerMap, normalizeTimeoutMs(timeout), callback)
    }

    /** post(url, paramMap, headerMap, callback):异步 POST,回调 Consumer<String>。 */
    fun httpPost(url: String, paramMap: Map<*, *>?, headerMap: Map<*, *>?, callback: Any?) {
        httpRequest("POST", url, paramMap, headerMap, 30_000L, callback)
    }

    /** post(url, paramMap, headerMap, timeout, callback)。 */
    fun httpPost(
        url: String, paramMap: Map<*, *>?, headerMap: Map<*, *>?,
        timeout: Long, callback: Any?
    ) {
        httpRequest("POST", url, paramMap, headerMap, normalizeTimeoutMs(timeout), callback)
    }

    /**
     * timeout 归一化:生态文档对 get/post 写「单位秒、默认 30」,而 download
     * 的语料实证有传毫秒(10000)的习惯。沿用 download 的启发式:小数值
     * (<1000)按秒换算,其余按毫秒 —— 文档派(30)与语料派(10000)都不误判。
     */
    private fun normalizeTimeoutMs(timeout: Long): Long =
        if (timeout in 1..999) timeout * 1000 else timeout

    private fun httpRequest(
        method: String,
        url: String,
        paramMap: Map<*, *>?,
        headerMap: Map<*, *>?,
        timeoutMs: Long,
        callback: Any?
    ) {
        val consumer = ScriptAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] $method 回调类型不支持/适配失败: ${callback.javaClass.name}")
            return
        }
        downloadPool.execute {
            val body = runCatching { httpRequestBlocking(method, url, paramMap, headerMap, timeoutMs) }
                .getOrElse {
                    Logger.e("[$pluginId] $method 请求失败 url=$url", it)
                    null
                }
            if (consumer != null) {
                runCatching { consumer.accept(body) }
                    .onFailure { Logger.e("[$pluginId] $method 回调执行失败", it) }
            }
        }
    }

    private fun httpRequestBlocking(
        method: String,
        url: String,
        paramMap: Map<*, *>?,
        headerMap: Map<*, *>?,
        timeoutMs: Long
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            val t = timeoutMs.coerceIn(1_000L, 600_000L).toInt()
            conn.connectTimeout = t
            conn.readTimeout = t
            conn.instanceFollowRedirects = true
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) WeBox")
            var contentType: String? = null
            headerMap?.forEach { (k, v) ->
                if (k != null && v != null) {
                    conn.setRequestProperty(k.toString(), v.toString())
                    if (k.toString().equals("Content-Type", ignoreCase = true)) {
                        contentType = v.toString()
                    }
                }
            }
            if (method == "POST") {
                val payload: ByteArray = when {
                    paramMap.isNullOrEmpty() -> ByteArray(0)
                    contentType?.contains("application/json", ignoreCase = true) == true -> {
                        val json = org.json.JSONObject()
                        paramMap.forEach { (k, v) ->
                            if (k != null && v != null) json.put(k.toString(), v)
                        }
                        json.toString().toByteArray(Charsets.UTF_8)
                    }
                    else -> paramMap.entries.joinToString("&") { (k, v) ->
                        val ek = java.net.URLEncoder.encode(k?.toString() ?: "", "UTF-8")
                        val ev = java.net.URLEncoder.encode(v?.toString() ?: "", "UTF-8")
                        "$ek=$ev"
                    }.toByteArray(Charsets.UTF_8)
                }
                if (contentType == null) {
                    conn.setRequestProperty(
                        "Content-Type", "application/x-www-form-urlencoded; charset=UTF-8"
                    )
                }
                conn.doOutput = true
                conn.outputStream.use { it.write(payload) }
            }
            val code = conn.responseCode
            // 有响应体就回传(4xx/5xx 的错误 JSON 对插件也有用,如 API 报错),
            // 只有 IO 异常才算失败回 null。
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readTextCapped(it, url) } ?: ""
            if (code !in 200..299) {
                Logger.w("[$pluginId] $method HTTP $code url=$url")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 文本响应读取:上限 10MB。异常大的响应先把内存吃满再失败没意义,
     * 超限截断并记 warn(公开行为口径不变,仍回传已读到的文本)。
     */
    private fun readTextCapped(stream: InputStream, url: String): String {
        val limit = 10 * 1024 * 1024
        val buf = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(chunk)
            if (n < 0) break
            val room = limit - total
            if (n > room) {
                if (room > 0) buf.write(chunk, 0, room)
                Logger.w("[$pluginId] HTTP 文本响应超过 10MB,已截断 url=$url")
                break
            }
            buf.write(chunk, 0, n)
            total += n
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    // ===== 音频(PluginAudioMethod)/ 设备步数 / 图片下载 =====

    /**
     * getDuration(filePath):音频时长毫秒,走平台 MediaMetadataRetriever
     * (mp3/wav/m4a 等平台可解格式)。silk 是微信私有格式,平台解析不了,
     * 失败返回 0 并打日志 —— WeKit 的同名实现是其自带 JNI 库,宿主没有
     * 对应原生库,不冒充。
     */
    fun getDuration(filePath: String): Long {
        return runCatching {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(filePath)
                retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrElse {
            Logger.w("[$pluginId] getDuration 失败 path=$filePath: $it")
            0L
        }
    }

    /** mp3ToSilk 二参形态:未实现桩(见下)。 */
    fun mp3ToSilk(mp3Path: String, silkPath: String): Int =
        mp3ToSilk(mp3Path, silkPath, 24000)

    /**
     * mp3ToSilk:未实现,返回 -1 并打明确日志。silk 编码需要专用编解码库
     * (WeKit 靠其自带 JNI 原生库,WeBox 未集成),没有可靠路线,不编造
     * 结果码。插件拿到 -1 即知失败(生态文档:0 才表示成功)。
     */
    fun mp3ToSilk(mp3Path: String, silkPath: String, hz: Int): Int {
        Logger.w("[$pluginId] mp3ToSilk 未实现:宿主未集成 silk 编解码库,返回 -1")
        return -1
    }

    /** silkToMp3 二参形态:未实现桩(见下)。 */
    fun silkToMp3(silkPath: String, mp3Path: String): Int =
        silkToMp3(silkPath, mp3Path, 24000)

    /** silkToMp3:未实现,返回 -1 并打明确日志(理由同 mp3ToSilk)。 */
    fun silkToMp3(silkPath: String, mp3Path: String, hz: Int): Int {
        Logger.w("[$pluginId] silkToMp3 未实现:宿主未集成 silk 编解码库,返回 -1")
        return -1
    }

    /**
     * uploadDeviceStep(step):上传微信运动步数。同 WeKit 的 生态兼容层:
     * 未混淆类 com.tencent.mm.plugin.sport.model.DeviceStepManager,
     * 静态无参方法拿实例,再调 (long 时间戳秒, long 步数) 方法。
     * 非正步数视为无效调用直接忽略(ApiSmokeTest 用 0 走校验路径)。
     */
    fun uploadDeviceStep(step: Long) {
        if (step <= 0) {
            Logger.w("[$pluginId] uploadDeviceStep 忽略非正步数: $step")
            return
        }
        runCatching {
            val cls = hostLoader.loadClass(
                "com.tencent.mm.plugin.sport.model.DeviceStepManager"
            )
            val getter = Reflect.allMethods(cls).firstOrNull { m ->
                Modifier.isStatic(m.modifiers) && m.parameterCount == 0
            } ?: error("DeviceStepManager 无静态无参实例方法")
            val manager = getter.invoke(null) ?: error("DeviceStepManager 实例为 null")
            val upload = Reflect.allMethods(cls).firstOrNull { m ->
                m.parameterCount == 2 &&
                    m.parameterTypes.all { it == Long::class.javaPrimitiveType }
            } ?: error("DeviceStepManager 无 (long,long) 上传方法")
            upload.invoke(manager, System.currentTimeMillis() / 1000, step)
            Logger.i("[$pluginId] uploadDeviceStep 已提交 step=$step")
        }.onFailure { Logger.e("[$pluginId] uploadDeviceStep 失败", it) }
    }

    /**
     * downloadImg(md5, cdnUrl, aesKey, savePath):未实现桩。生态语义是从
     * 微信 CDN 拉 aes 加密的原图并解密落盘;WeKit 的 生态兼容层对它也只是
     * 占位(把参数当普通 URL 直下),没有实证的 CDN 解密路线,故只打明确
     * 日志并忽略,不冒充下载成功。
     */
    fun downloadImg(md5: String, cdnUrl: String, aesKey: String, savePath: String) {
        Logger.w(
            "[$pluginId] downloadImg 未实现:CDN 加密图片下载无实证路线," +
                "本次调用已忽略 savePath=$savePath"
        )
    }

    /** downloadImg(ImageMsg, savePath):未实现桩(理由同上)。 */
    fun downloadImgBean(imageMsg: Any?, savePath: String) {
        Logger.w(
            "[$pluginId] downloadImg(ImageMsg) 未实现:CDN 加密图片下载无实证路线," +
                "本次调用已忽略 savePath=$savePath"
        )
    }

    // ===== 第四批:朋友圈(PluginSnsMethod,实现见 WeChatSnsSender) =====

    /** uploadText(content):发纯文字朋友圈。 */
    fun uploadText(content: String): Boolean =
        WeChatSnsSender.uploadText(content, null, null)

    /** uploadText(content, sdkId, sdkAppName):带 SDK 标识的纯文字朋友圈。 */
    fun uploadText(content: String, sdkId: String?, sdkAppName: String?): Boolean =
        WeChatSnsSender.uploadText(content, sdkId, sdkAppName)

    /**
     * uploadText(JSONObject):键 content / sdkId / sdkAppName
     * (生态文档的 JSONObject 形态)。content 为空返回 false。
     */
    fun uploadTextJson(jsonObj: JSONObject): Boolean {
        val content = jsonObj.optString("content", "")
        if (content.isEmpty()) {
            Logger.w("[$pluginId] uploadText(JSONObject) content 为空")
            return false
        }
        return WeChatSnsSender.uploadText(
            content,
            jsonObj.optString("sdkId", "").ifEmpty { null },
            jsonObj.optString("sdkAppName", "").ifEmpty { null }
        )
    }

    /**
     * uploadTextAndPicList(content, picPathList[, sdkId, sdkAppName]):
     * picPathList 接受 List 或单个 String 路径(PRELUDE 只按参数个数
     * 分发,这里做归一化)。图片不存在同步返回 false。
     */
    fun uploadTextAndPicList(
        content: String,
        pics: Any?,
        sdkId: String?,
        sdkAppName: String?
    ): Boolean {
        val paths = when (pics) {
            null -> emptyList()
            is String -> listOf(pics)
            is Collection<*> -> pics.map { it?.toString() ?: "" }
            else -> {
                Logger.w("[$pluginId] uploadTextAndPicList 图片参数类型不支持: ${pics.javaClass.name}")
                return false
            }
        }
        return WeChatSnsSender.uploadTextAndPics(content, paths, sdkId, sdkAppName)
    }

    /**
     * uploadTextAndPicList(JSONObject):键 content / picPathList /
     * sdkId / sdkAppName(生态文档的 JSONObject 形态)。
     */
    fun uploadTextAndPicListJson(jsonObj: JSONObject): Boolean {
        val content = jsonObj.optString("content", "")
        val arr = jsonObj.optJSONArray("picPathList")
        val paths = ArrayList<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val p = arr.optString(i, "")
                if (p.isNotEmpty()) paths.add(p)
            }
        }
        if (paths.isEmpty()) {
            Logger.w("[$pluginId] uploadTextAndPicList(JSONObject) picPathList 为空")
            return false
        }
        return WeChatSnsSender.uploadTextAndPics(
            content,
            paths,
            jsonObj.optString("sdkId", "").ifEmpty { null },
            jsonObj.optString("sdkAppName", "").ifEmpty { null }
        )
    }

    // ===== 第四批:appmsg XML 变体(PluginMsgMethod,实现见 WeChatXmlMsgSender) =====

    /** sendXmlMsg(talker, xml):发送任意 appmsg XML(WeKit 兼容层同名项)。 */
    fun sendXmlMsg(talker: String, xml: String): Boolean =
        WeChatXmlMsgSender.sendXmlAppMsg(talker, xml)

    /** sendCipherMsg(talker, title, content):密文消息。 */
    fun sendCipherMsg(talker: String, title: String, content: String): Boolean =
        WeChatXmlMsgSender.sendCipherMsg(talker, title, content)

    /** sendNoteMsg(talker, content):接龙消息。 */
    fun sendNoteMsg(talker: String, content: String): Boolean =
        WeChatXmlMsgSender.sendNoteMsg(talker, content)

    /** sendAppBrandMsg(talker, title, pagePath, ghName):小程序消息。 */
    fun sendAppBrandMsg(talker: String, title: String, pagePath: String, ghName: String): Boolean =
        WeChatXmlMsgSender.sendAppBrandMsg(talker, title, pagePath, ghName)

    /**
     * sendText(talker, content, callback):生态文档的三参形态。
     * 回调经 ScriptAdapters 适配(脚本对象/Consumer 均可),收到的是
     * 「是否已提交」的 Boolean —— 生态文档称回调参数为服务端 msgId,
     * 但宿主发送通道是 fire-and-forget、拿不到 svrId,WeKit 的同类
     * 兼容层同样回传其 sendText 的 Boolean 结果,这里与 WeKit 对齐。
     * 返回值同普通 sendText:true=已提交到发送线程。
     */
    fun sendTextCb(talker: String, content: String, callback: Any?): Boolean {
        val submitted = WeChatSender.sendText(talker, content)
        val consumer = ScriptAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] sendText 回调类型不支持/适配失败: ${callback.javaClass.name}")
        }
        if (consumer != null) {
            runCatching { consumer.accept(submitted) }
                .onFailure { Logger.e("[$pluginId] sendText 回调执行失败", it) }
        }
        return submitted
    }

    // ===== 第四批:NetScene 直送(WeKit 兼容层额外项,非 生态文档) =====

    /**
     * sendNetScene(scene) / addToQueue(scene):把已组装的 NetScene
     * 对象入队到微信 MMKernel 队列(同 verifyUser 的入队通道)。
     * null 直接忽略并打日志。
     */
    fun sendNetScene(scene: Any?) {
        if (scene == null) {
            Logger.w("[$pluginId] sendNetScene 忽略 null 参数")
            return
        }
        WeChatSender.runAsync("sendNetScene") {
            val ok = WeChatSender.enqueueScene(scene)
            Logger.i("[$pluginId] sendNetScene 入队=$ok scene=${scene.javaClass.name}")
        }
    }

    // ===== 第四批:未实现桩(调用只打日志,不静默失败) =====

    /**
     * compileSnapshot / evalSnapshot:生态的 bshs 快照是其闭源引擎的
     * 私有格式,宿主的补丁版 BeanShell 无快照编译/求值能力,WeKit 的
     * 快照反编译亦依赖其私有密钥 —— 无兼容路线,留桩打日志。
     */
    fun compileSnapshot(path: String) {
        Logger.w("[$pluginId] compileSnapshot 未实现:生态快照格式为其闭源引擎私有格式,本次调用已忽略 path=$path")
    }

    /** evalSnapshot(path):未实现桩(理由同 compileSnapshot)。 */
    fun evalSnapshot(path: String) {
        Logger.w("[$pluginId] evalSnapshot 未实现:生态快照格式为其闭源引擎私有格式,本次调用已忽略 path=$path")
    }

    /** evalSnapshot(InputStream):未实现桩(理由同 compileSnapshot)。 */
    fun evalSnapshotStream(input: java.io.InputStream) {
        Logger.w("[$pluginId] evalSnapshot(InputStream) 未实现:生态快照格式为其闭源引擎私有格式,本次调用已忽略")
    }

    // ===== 第五批:菜单注册(转正) + UI 辅助 =====

    /**
     * 当前菜单收集会话:由 PluginHost 在分发 onCreateChatItemMenu /
     * onCreateHomePopMenu / onCreateConversationItemMenu 期间挂上,
     * 分发结束即摘除。add*MenuItem 只在会话内登记(生态文档:在其他
     * 位置调用会被忽略),登记结果由 PluginHost 收集后交给
     * WeChatUiHooks 注入微信真实菜单,点击时才回调 action。
     */
    @Volatile
    var menuSession: MenuCollectSession? = null

    /** addChatItemMenuItem(title, icon, action):只能在 onCreateChatItemMenu 中调用(生态文档)。icon 为内置图标名,宿主统一用默认图标(与 生态现行行为一致)。 */
    fun addChatItemMenuItem(title: String, icon: String, action: Any?) {
        collectMenuItem(MENU_KIND_CHAT, title, icon, action, "addChatItemMenuItem")
    }

    /** addHomePopMenuItem(title, icon, action):只能在 onCreateHomePopMenu 中调用(生态文档)。 */
    fun addHomePopMenuItem(title: String, icon: String, action: Any?) {
        collectMenuItem(MENU_KIND_HOME, title, icon, action, "addHomePopMenuItem")
    }

    /** addConversationItemMenuItem(title, action):只能在 onCreateConversationItemMenu 中调用(生态文档);该菜单无图标参数。 */
    fun addConversationItemMenuItem(title: String, action: Any?) {
        collectMenuItem(MENU_KIND_CONVERSATION, title, null, action, "addConversationItemMenuItem")
    }

    private fun collectMenuItem(kind: Int, title: String, icon: String?, action: Any?, api: String) {
        val session = menuSession
        if (session == null || session.kind != kind) {
            Logger.w("[$pluginId] $api 只能在对应的菜单创建回调中调用,本次登记已忽略 title=$title")
            return
        }
        if (title.isBlank()) {
            Logger.w("[$pluginId] $api 标题为空,已忽略")
            return
        }
        // 生态文档:同一插件在同一次构建中添加相同标题时只保留第一项
        if (session.items.any { it.title == title }) return
        session.items.add(CollectedMenuItem(pluginId, title, icon, action))
    }

    /** getInputText:读当前聊天页输入框文本(不在聊天页/未捕获到输入框时为空串)。 */
    fun getInputText(): String = WeChatUiHooks.getInputText()

    /** setInputText:把文本写进当前聊天页输入框(经主线程执行);成功返回 true。 */
    fun setInputText(text: String): Boolean = WeChatUiHooks.setInputText(text)

    // ===== 身份 =====

    fun getTargetTalker(): String = CurrentConversation.targetTalker

    /** getCurrentTalker:getTargetTalker 的同义别名(生态文档名为 getTargetTalker)。 */
    fun getCurrentTalker(): String = CurrentConversation.targetTalker

    // ===== 第六批:UI 家族扩容(页面打开 / 当前界面查询 / 对话框 / 会话状态) =====
    // 页面打开与对话框实现在 WeChatUiExt,会话状态在
    // WeChatConversationState;本节只做参数校验与回调接线:对话框的
    // 按钮/结果回调一律经 PluginHost 分发(dispatchLock 串行),不在
    // UI 线程的监听里直接跑插件代码。

    /** openChat(talker):打开与某人的聊天页;空 talker 返回 false。 */
    fun openChat(talker: String): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] openChat 忽略空 talker")
            return false
        }
        return WeChatUiExt.openChat(talker)
    }

    /** openContactInfo(wxid):打开好友资料页;空 wxid 返回 false。 */
    fun openContactInfo(wxid: String): Boolean {
        if (wxid.isBlank()) {
            Logger.w("[$pluginId] openContactInfo 忽略空 wxid")
            return false
        }
        return WeChatUiExt.openContactInfo(wxid)
    }

    /** openContactSettings(wxid):打开好友资料设置页;空 wxid 返回 false。 */
    fun openContactSettings(wxid: String): Boolean {
        if (wxid.isBlank()) {
            Logger.w("[$pluginId] openContactSettings 忽略空 wxid")
            return false
        }
        return WeChatUiExt.openContactSettings(wxid)
    }

    /** openUserMoments(wxid):打开某人的朋友圈页;空 wxid 返回 false。 */
    fun openUserMoments(wxid: String): Boolean {
        if (wxid.isBlank()) {
            Logger.w("[$pluginId] openUserMoments 忽略空 wxid")
            return false
        }
        return WeChatUiExt.openUserMoments(wxid)
    }

    /** openMoments():打开朋友圈时间线。 */
    fun openMoments(): Boolean = WeChatUiExt.openMoments()

    /** openScan():打开扫一扫。 */
    fun openScan(): Boolean = WeChatUiExt.openScan()

    /** openWeChatSettings():打开微信设置页。 */
    fun openWeChatSettings(): Boolean = WeChatUiExt.openWeChatSettings()

    /** openFavorites():打开收藏页。 */
    fun openFavorites(): Boolean = WeChatUiExt.openFavorites()

    /** openFinder():打开视频号主页。 */
    fun openFinder(): Boolean = WeChatUiExt.openFinder()

    /** openAddFriends():打开添加朋友页。 */
    fun openAddFriends(): Boolean = WeChatUiExt.openAddFriends()

    /**
     * openActivity(className, extras):通用页面打开 —— 以显式组件打开
     * 任意微信内部 Activity(宿主自创,供命名 API 没覆盖的页面使用)。
     * extras 为 String→String 的 Map(可为 null);空类名返回 false。
     */
    fun openActivity(className: String, extras: Map<*, *>?): Boolean {
        if (className.isBlank()) {
            Logger.w("[$pluginId] openActivity 忽略空类名")
            return false
        }
        val map = LinkedHashMap<String, String>()
        extras?.forEach { (k, v) ->
            if (k != null && v != null) map[k.toString()] = v.toString()
        }
        return WeChatUiExt.openActivity(className, map)
    }

    /** getCurrentActivity():当前界面 Activity 的完整类名(取不到为空串)。 */
    fun getCurrentActivityName(): String = WeChatUiExt.getCurrentActivityName()

    /** isInChat():当前是否在聊天页。 */
    fun isInChat(): Boolean = WeChatUiExt.isInChat()

    /** getCurrentPage():当前页面标识(home/chat/moments/settings/contact_info/webview 或简单类名)。 */
    fun getCurrentPage(): String = WeChatUiExt.getCurrentPage()

    /** isForeground():微信是否在前台。 */
    fun isForeground(): Boolean = WeChatUiExt.isForeground()

    /**
     * showDialog(title, content, onOk, onCancel):在当前界面弹对话框
     * (优先微信 MMAlert,退回系统 AlertDialog)。onOk/onCancel 为无参
     * 回调(可为 null),经 PluginHost 分发执行。标题与内容同时为空
     * 返回 false。
     */
    fun showDialog(title: String, content: String, onOk: Any?, onCancel: Any?): Boolean {
        if (title.isBlank() && content.isBlank()) {
            Logger.w("[$pluginId] showDialog 忽略空标题与空内容")
            return false
        }
        return WeChatUiExt.showDialog(
            title, content, "确定", "取消",
            onOk = {
                if (onOk != null) {
                    PluginHost.dispatchCallbackAction(pluginId, onOk, "showDialog 确定")
                }
            },
            onCancel = {
                if (onCancel != null) {
                    PluginHost.dispatchCallbackAction(pluginId, onCancel, "showDialog 取消")
                }
            }
        )
    }

    /**
     * showConfirmDialog(title, content, callback):确认框,callback 为
     * Consumer<Boolean>(确定 true / 取消 false),经 PluginHost 分发。
     * 标题与内容同时为空返回 false。
     */
    fun showConfirmDialog(title: String, content: String, callback: Any?): Boolean {
        if (title.isBlank() && content.isBlank()) {
            Logger.w("[$pluginId] showConfirmDialog 忽略空标题与空内容")
            return false
        }
        return WeChatUiExt.showConfirmDialog(title, content) { result ->
            if (callback != null) {
                PluginHost.dispatchConsumerCallback(pluginId, callback, result, "showConfirmDialog")
            }
        }
    }

    /**
     * showInputDialog(title, hint, callback):输入框弹窗,callback 为
     * Consumer<String?>(确定回传输入文本 / 取消回传 null),经
     * PluginHost 分发。标题为空返回 false。
     */
    fun showInputDialog(title: String, hint: String, callback: Any?): Boolean {
        if (title.isBlank()) {
            Logger.w("[$pluginId] showInputDialog 忽略空标题")
            return false
        }
        return WeChatUiExt.showInputDialog(title, hint, "") { text ->
            if (callback != null) {
                PluginHost.dispatchConsumerCallback(pluginId, callback, text, "showInputDialog")
            }
        }
    }

    /** setConversationTop(talker, top):置顶/取消置顶会话;空 talker 返回 false。 */
    fun setConversationTop(talker: String, top: Boolean): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] setConversationTop 忽略空 talker")
            return false
        }
        return WeChatConversationState.setTop(talker, top)
    }

    /** isConversationTop(talker):会话是否已置顶;空 talker 返回 false。 */
    fun isConversationTop(talker: String): Boolean {
        if (talker.isBlank()) return false
        return WeChatConversationState.isTop(talker)
    }

    /** setConversationDnd(talker, dnd):设置消息免打扰(仅非群;群返回 false);空 talker 返回 false。 */
    fun setConversationDnd(talker: String, dnd: Boolean): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] setConversationDnd 忽略空 talker")
            return false
        }
        return WeChatConversationState.setDnd(talker, dnd)
    }

    /** isConversationDnd(talker):会话是否免打扰;空 talker 返回 false。 */
    fun isConversationDnd(talker: String): Boolean {
        if (talker.isBlank()) return false
        return WeChatConversationState.isDnd(talker)
    }

    /** markConversationRead(talker):清除某会话未读;空 talker 返回 false。 */
    fun markConversationRead(talker: String): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] markConversationRead 忽略空 talker")
            return false
        }
        return WeChatConversationState.markRead(talker)
    }

    /** markAllConversationsRead():清除全部会话未读,返回处理数。 */
    fun markAllConversationsRead(): Int = WeChatConversationState.markAllRead()

    /** getUnreadCount(talker):某会话未读数(自创,查 rconversation);空 talker 返回 0。 */
    fun getUnreadCount(talker: String): Int {
        if (talker.isBlank()) return 0
        return WeChatConversationState.getUnreadCount(talker)
    }

    /** getTotalUnreadCount():全部会话未读总数(自创)。 */
    fun getTotalUnreadCount(): Int = WeChatConversationState.getTotalUnreadCount()

    /** getChatInfo(talker):会话信息包(自创:显示名/是否群/成员数/未读/置顶/免打扰);空 talker 返回空 Map。 */
    fun getChatInfo(talker: String): Map<String, Any?> {
        if (talker.isBlank()) return emptyMap()
        return WeChatConversationState.getChatInfo(talker)
    }

    // ===== 第七批:聊天界面家族补项(群信息页 / 发朋友圈 / 当前聊天信息 / 键盘) =====

    /** openChatroomInfo(talker):打开群聊信息页;空 talker 或非群 id 返回 false(该页只接受群 id)。 */
    fun openChatroomInfo(talker: String): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] openChatroomInfo 忽略空 talker")
            return false
        }
        if (!talker.endsWith("@chatroom") && !talker.endsWith("@im.chatroom")) {
            Logger.w("[$pluginId] openChatroomInfo 忽略非群 id: $talker")
            return false
        }
        return WeChatUiExt.openChatroomInfo(talker)
    }

    /** openSnsPost():打开发朋友圈编辑页(空白图文编辑)。 */
    fun openSnsPost(): Boolean = WeChatUiExt.openSnsPost()

    /**
     * getCurrentChatInfo():当前聊天会话的信息包(自创打包:
     * getChatInfo(getTargetTalker()));不在聊天页(无当前会话或
     * 当前界面不是聊天页)返回 null。
     */
    fun getCurrentChatInfo(): Map<String, Any?>? {
        val talker = CurrentConversation.targetTalker
        if (talker.isBlank() || !WeChatUiExt.isInChat()) return null
        return getChatInfo(talker)
    }

    /** showKeyboard():弹出软键盘(聚焦当前聊天输入框);不在聊天页返回 false。 */
    fun showKeyboard(): Boolean = WeChatUiHooks.showKeyboard()

    /** hideKeyboard():收起软键盘;不在聊天页返回 false。 */
    fun hideKeyboard(): Boolean = WeChatUiHooks.hideKeyboard()

    // ===== 第八批:批发扩容(会话列表 / 聊天界面 / 个人 / 通讯录 / 发现 / 系统工具 / 红包) =====
    // 实现分别在 WeChatConversationState(会话列表)、WeChatUiExt /
    // WeChatUiHooks(界面)、WeChatContacts(通讯录/消息查)、
    // WeChatSystemExt(系统工具)、WeChatRedPacket(红包);本节只做
    // 参数校验与转发。各 API 的证据与置信度见 README 第八批条目。

    /** getConversationList():全部会话打包列表(显示名/未读/置顶/免打扰/最后消息摘要,按时间倒序)。 */
    fun getConversationList(): List<Map<String, Any?>> =
        WeChatConversationState.getConversationList()

    /** getTopConversations():只含置顶会话的列表。 */
    fun getTopConversations(): List<Map<String, Any?>> =
        WeChatConversationState.getTopConversations()

    /** searchConversation(keyword):按会话 id/显示名/摘要搜会话;空关键词返回空列表。 */
    fun searchConversation(keyword: String): List<Map<String, Any?>> {
        if (keyword.isBlank()) return emptyList()
        return WeChatConversationState.searchConversation(keyword)
    }

    /** deleteConversation(talker):删会话不删聊天记录(微信原生「不显示该聊天」);空 talker 返回 false。 */
    fun deleteConversation(talker: String): Boolean {
        if (talker.isBlank()) {
            Logger.w("[$pluginId] deleteConversation 忽略空 talker")
            return false
        }
        return WeChatConversationState.deleteConversation(talker)
    }

    /** switchToTab(name):按名切主页 tab(wechat/contacts/discover/me 或 微信/通讯录/发现/我)。 */
    fun switchToTab(name: String): Boolean = WeChatUiExt.switchToTabByName(name)

    /** switchToTabIndex(index):按序号切主页 tab(0 微信 / 1 通讯录 / 2 发现 / 3 我)。 */
    fun switchToTabIndex(index: Int): Boolean = WeChatUiExt.switchToTab(index)

    /** clickSendButton():点击聊天页发送按钮(走微信原生发送监听);不在聊天页/输入为空返回 false。 */
    fun clickSendButton(): Boolean = WeChatUiHooks.clickSendButton()

    /** sendInputContent():把当前输入框内容直接发出并清空输入框;不在聊天页/输入为空返回 false。 */
    fun sendInputContent(): Boolean = WeChatUiHooks.sendInputContent()

    /** getChatTitle():当前聊天页标题文本;不在聊天页返回空串。 */
    fun getChatTitle(): String = WeChatUiExt.getChatTitle()

    /** openAddressBook():打开通讯录 —— 通讯录是主页 tab 而非独立 Activity,等价 switchToTab(1)。 */
    fun openAddressBook(): Boolean = WeChatUiExt.switchToTab(1)

    /**
     * getSelfInfo():本人资料打包 —— wxid / alias(微信号)/ nickname /
     * avatarUrl(大图)/ gender(1 男 / 2 女 / 0 未设置)/ signature /
     * country / province / city。来源:ConfigStorage 资料键(WeKit
     * SelfProfileField)+ img_flag 头像,拿不到的字段为空串/0。
     */
    fun getSelfInfo(): Map<String, Any?> {
        val wxid = SelfInfo.wxId
        val info = LinkedHashMap<String, Any?>()
        info["wxid"] = wxid
        info["alias"] = SelfInfo.alias
        info["nickname"] = runCatching { SelfInfo.nickname }.getOrDefault("")
        info["avatarUrl"] = if (wxid.isEmpty()) "" else
            runCatching { WeChatContacts.getAvatarUrl(wxid, true) }.getOrDefault("")
        info["gender"] = runCatching { SelfInfo.gender }.getOrDefault(0)
        info["signature"] = runCatching { SelfInfo.signature }.getOrDefault("")
        info["country"] = runCatching { SelfInfo.countryCode }.getOrDefault("")
        info["province"] = runCatching { SelfInfo.province }.getOrDefault("")
        info["city"] = runCatching { SelfInfo.city }.getOrDefault("")
        return info
    }

    /** openSelfInfo():打开个人信息页(setting_new 容器 + 个人信息组,失败回退旧版页)。 */
    fun openSelfInfo(): Boolean = WeChatUiExt.openSelfInfo()

    /** openMyQrCode():打开我的二维码页。 */
    fun openMyQrCode(): Boolean = WeChatUiExt.openMyQrCode()

    /** openShopping():打开购物页(MallIndexUIv2)。 */
    fun openShopping(): Boolean = WeChatUiExt.openShopping()

    /** openMomentsMsg():打开朋友圈互动消息页(全部互动)。 */
    fun openMomentsMsg(): Boolean = WeChatUiExt.openMomentsMsg()

    /** searchContact(keyword):按昵称/备注/wxid/微信号模糊查好友;空关键词返回空列表。 */
    fun searchContact(keyword: String): List<FriendInfo> {
        if (keyword.isBlank()) return emptyList()
        return WeChatContacts.searchContacts(keyword)
    }

    /** getFriendInfo(wxid):单个好友的完整 FriendInfo;查不到返回 null。 */
    fun getFriendInfo(wxid: String): FriendInfo? {
        if (wxid.isBlank()) return null
        return WeChatContacts.getFriendInfo(wxid)
    }

    /** getContactCount():好友总数。 */
    fun getContactCount(): Int = WeChatContacts.getContactCount()

    /** getBlackList():黑名单好友列表(rcontact type 黑名单位)。 */
    fun getBlackList(): List<FriendInfo> = WeChatContacts.getBlackList()

    /** getNewFriendList():收到的好友申请列表(wxid/ticket/scene/content)。 */
    fun getNewFriendList(): List<Map<String, Any?>> = WeChatContacts.getNewFriendList()

    /** getContactInfo(wxid):单个联系人全字段打包(rcontact + img_flag);查不到返回 null。 */
    fun getContactInfo(wxid: String): Map<String, Any?>? {
        if (wxid.isBlank()) return null
        return WeChatContacts.getContactInfo(wxid)
    }

    /** getChatroomInfo(chatroomId):群详情打包(群名/群主/人数/公告);查不到返回 null。 */
    fun getChatroomInfo(chatroomId: String): Map<String, Any?>? {
        if (chatroomId.isBlank()) return null
        return WeChatContacts.getChatroomInfo(chatroomId)
    }

    /**
     * getSnsList(limit):最近朋友圈列表(SnsInfo 表,独立 SNS 库)。
     * SNS 库连接靠写事件截获,本进程还没写过朋友圈表时返回空列表
     * (先打开一次朋友圈);content 为 protobuf 字节的 UTF-8 解码串,
     * 非 XML 原文(见 WeChatSnsQuery 类头)。
     */
    fun getSnsList(limit: Int): List<Map<String, Any?>> = WeChatSnsQuery.getSnsList(limit)

    /** getSnsById(snsId):按 snsId 查单条朋友圈;查不到返回 null。 */
    fun getSnsById(snsId: Long): Map<String, Any?>? {
        if (snsId == 0L) return null
        return WeChatSnsQuery.getSnsById(snsId)
    }

    /** getMessageById(msgId):按本地 msgId 查单条消息(扫尾差集);查不到返回 null。 */
    fun getMessageById(msgId: Long): MsgInfoBean? {
        if (msgId <= 0) return null
        return WeChatContacts.getMessageById(msgId)
    }

    /** getMessageBySvrId(svrId):按服务端 msgSvrId 查单条消息(扫尾差集);查不到返回 null。 */
    fun getMessageBySvrId(svrId: Long): MsgInfoBean? {
        if (svrId <= 0) return null
        return WeChatContacts.getMessageBySvrId(svrId)
    }

    /** getRedPacketInfo(msgId):只读解析一条红包消息(金额不在消息 XML 内,不提供);消息不存在返回 null。 */
    fun getRedPacketInfo(msgId: Long): Map<String, Any?>? {
        if (msgId <= 0) return null
        return WeChatRedPacket.getInfo(msgId)
    }

    /**
     * openRedPacket(msgId):打开该红包的宿主领取页(「开」由用户自己
     * 点,宿主不发领取请求)。**敏感自动化:自动打开红包领取页可能
     * 触发微信风控,谨慎使用。** 非红包/不存在返回 false。
     */
    fun openRedPacket(msgId: Long): Boolean {
        if (msgId <= 0) return false
        return WeChatRedPacket.open(msgId)
    }

    /** showToast(text):微信进程内 Toast(无插件前缀);空文本返回 false。 */
    fun showToast(text: String): Boolean = WeChatSystemExt.showToast(text)

    /** getClipboardText():系统剪贴板纯文本(无内容为空串)。 */
    fun getClipboardText(): String = WeChatSystemExt.getClipboardText()

    /** setClipboardText(text):写系统剪贴板纯文本。 */
    fun setClipboardText(text: String): Boolean = WeChatSystemExt.setClipboardText(text)

    /** vibrate(ms):震动指定毫秒;非正数返回 false。 */
    fun vibrate(ms: Long): Boolean = WeChatSystemExt.vibrate(ms)

    /** saveImageToGallery(path):把本地图片存进系统相册(需 Android 10+);文件不存在返回 false。 */
    fun saveImageToGallery(path: String): Boolean {
        if (path.isBlank()) return false
        return WeChatSystemExt.saveImageToGallery(path)
    }

    /** getDeviceModel():设备型号(Build 直读)。 */
    fun getDeviceModel(): String = WeChatSystemExt.getDeviceModel()

    /** getAndroidVersion():系统版本串("Android 14 (API 34)" 形态)。 */
    fun getAndroidVersion(): String = WeChatSystemExt.getAndroidVersion()

    /** getWeChatVersionName():当前微信版本名(如 8.0.80)。 */
    fun getWeChatVersionName(): String = PluginHost.hostVerName

    /** openUrl(url):用系统浏览器打开 http/https 链接;其他协议返回 false。 */
    fun openUrl(url: String): Boolean {
        if (url.isBlank()) return false
        return WeChatSystemExt.openUrl(url)
    }

    /** getBatteryLevel():电量百分比 0..100,失败返回 -1。 */
    fun getBatteryLevel(): Int = WeChatSystemExt.getBatteryLevel()

    /** isCharging():是否正在充电(含已充满)。 */
    fun isCharging(): Boolean = WeChatSystemExt.isCharging()

    /** getNetworkType():"wifi" / "mobile" / "none" / "other"。 */
    fun getNetworkType(): String = WeChatSystemExt.getNetworkType()

    /** isScreenOn():屏幕是否点亮。 */
    fun isScreenOn(): Boolean = WeChatSystemExt.isScreenOn()

    /**
     * isNightMode():宿主当前是否夜间模式(供插件整页界面/面板配色)。
     * 读微信 Application 的 uiMode,与宿主管理弹窗的判定同口径。
     */
    fun isNightMode(): Boolean {
        val ctx = app() ?: return false
        return (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    /** restartWeChat():挂拉起闹钟后杀本进程重启微信(只应在主进程调用)。 */
    fun restartWeChat(): Boolean = WeChatSystemExt.restartWeChat()

    /** openAppDetailSettings():打开微信在系统设置里的应用详情页。 */
    fun openAppDetailSettings(): Boolean = WeChatSystemExt.openAppDetailSettings()

    fun getLoginWxid(): String = SelfInfo.wxId

    /** getLoginAlias:当前账号微信号(ConfigStorage 键 42);未设置时按 生态文档回退 wxid。 */
    fun getLoginAlias(): String {
        val alias = SelfInfo.alias
        return alias.ifEmpty { SelfInfo.wxId }
    }

    // ===== DexKit(PluginDexKitMethod) =====

    /** 参数可为 List / 数组 / Set / 单个字符串,统一归一化。 */
    private fun normalizeStrings(arg: Any?): List<String> {
        return when (arg) {
            null -> emptyList()
            is String -> listOf(arg)
            is Collection<*> -> arg.mapNotNull { it?.toString() }
            is Array<*> -> arg.mapNotNull { it?.toString() }
            else -> listOf(arg.toString())
        }
    }

    fun findClassList(usingStrings: Any?): List<Class<*>> {
        val r = resolver ?: return emptyList()
        val strings = normalizeStrings(usingStrings).toSet()
        if (strings.isEmpty()) return emptyList()
        return r.findClassNames(strings).mapNotNull { name ->
            runCatching { hostLoader.loadClass(name) }.getOrNull()
        }
    }

    /** 只返回方法(构造器不在 v1 返回范围内,见 README)。 */
    fun findMemberList(usingStrings: Any?): List<Member> {
        val r = resolver ?: return emptyList()
        val strings = normalizeStrings(usingStrings).toSet()
        if (strings.isEmpty()) return emptyList()
        return r.findMethods(hostLoader, strings)
    }

    // ===== Hook(PluginHookMethod) =====

    fun hookBefore(member: Any?, callback: Any?): HookHandle {
        // 回调形态统一经 ScriptAdapters 归一成真 Consumer 再分发:真 Consumer
        // 实例、Script* 镜像实例、以及 bsh 脚本对象(bsh.This,经 getInterface
        // 拿 Proxy 实现 —— 真机上唯一可靠的脚本回调形态,见 ScriptFn.kt 文件头)。
        // 都不匹配则打警告,避免回调被静默丢弃还无从排查;bsh 适配过程自身
        // 的失败原因由 ScriptAdapters 打日志。
        val consumer = ScriptAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] hookBefore 回调类型不支持/适配失败: ${callback.javaClass.name}")
        }
        return doHook(member) { unhook ->
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    consumer?.accept(param)
                }
            }
        }
    }

    fun hookAfter(member: Any?, callback: Any?): HookHandle {
        // 回调适配同 hookBefore(真 Consumer / Script* 镜像 / bsh 脚本对象)。
        val consumer = ScriptAdapters.asConsumer(callback)
        if (callback != null && consumer == null) {
            Logger.w("[$pluginId] hookAfter 回调类型不支持/适配失败: ${callback.javaClass.name}")
        }
        return doHook(member) { _ ->
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    consumer?.accept(param)
                }
            }
        }
    }

    fun hookReplace(member: Any?, function: Any?): HookHandle {
        // 回调适配同 hookBefore(真 Function / Script* 镜像 / bsh 脚本对象,
        // 脚本对象需在命名空间里定义 apply(param) 方法)。
        val fn = ScriptAdapters.asFunction(function)
        if (function != null && fn == null) {
            Logger.w("[$pluginId] hookReplace 回调类型不支持/适配失败: ${function.javaClass.name}")
        }
        return doHook(member) { _ ->
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (fn != null) param.result = fn.apply(param)
                }
            }
        }
    }

    private fun doHook(member: Any?, hookFactory: (Any?) -> XC_MethodHook): HookHandle {
        val handle = runCatching {
            val unhook = when (member) {
                is Method -> XposedBridge.hookMethod(member, hookFactory(null))
                is Constructor<*> -> XposedBridge.hookMethod(member, hookFactory(null))
                else -> {
                    Logger.w("[$pluginId] hook 目标不是方法/构造器: $member")
                    null
                }
            }
            HookHandle(unhook)
        }.getOrElse {
            Logger.e("[$pluginId] hook 失败", it)
            HookHandle(null)
        }
        if (handle.isActive) onHookRegistered(handle)
        return handle
    }

    fun unhook(handle: Any?) {
        (handle as? HookHandle)?.unhook()
    }

    // ===== 反射(PluginReflectMethod) =====

    private fun targetClass(target: Any?): Class<*>? = when (target) {
        is Class<*> -> target
        null -> null
        else -> target.javaClass
    }

    fun firstMethod(target: Any?, name: String): Method? {
        val cls = targetClass(target) ?: return null
        return Reflect.allMethods(cls).firstOrNull { it.name == name }
    }

    fun firstMethod(target: Any?, name: String, paramCount: Int): Method? {
        val cls = targetClass(target) ?: return null
        return Reflect.allMethods(cls).firstOrNull { it.name == name && it.parameterCount == paramCount }
    }

    fun firstConstructor(target: Any?, paramCount: Int): Constructor<*>? {
        val cls = targetClass(target) ?: return null
        return cls.declaredConstructors.firstOrNull { it.parameterCount == paramCount }
            ?.apply { isAccessible = true }
    }

    fun firstField(target: Any?, name: String): java.lang.reflect.Field? {
        val cls = targetClass(target) ?: return null
        return Reflect.allFields(cls).firstOrNull { it.name == name }
    }

    fun invokeMethod(target: Any?, name: String): Any? =
        invokeMethodInternal(target, name, null, null)

    fun invokeMethod(target: Any?, name: String, params: Array<Any?>): Any? =
        invokeMethodInternal(target, name, null, params)

    fun invokeMethod(target: Any?, name: String, paramCount: Int): Any? =
        invokeMethodInternal(target, name, paramCount, null)

    fun invokeMethod(target: Any?, name: String, paramCount: Int, params: Array<Any?>): Any? =
        invokeMethodInternal(target, name, paramCount, params)

    private fun invokeMethodInternal(
        target: Any?,
        name: String,
        paramCount: Int?,
        params: Array<Any?>?
    ): Any? {
        val cls = targetClass(target) ?: return null
        val method = Reflect.allMethods(cls).firstOrNull { m ->
            m.name == name && (paramCount == null || m.parameterCount == paramCount) &&
                (params == null || m.parameterCount == params.size)
        } ?: return null
        val receiver = if (target is Class<*> || Modifier.isStatic(method.modifiers)) null else target
        return runCatching { method.invoke(receiver, *(params ?: emptyArray())) }
            .getOrElse {
                Logger.e("[$pluginId] invokeMethod $name 失败", it)
                null
            }
    }

    fun createInstance(target: Any?, paramCount: Int): Any? =
        createInstanceInternal(target, paramCount, null)

    fun createInstance(target: Any?, paramCount: Int, params: Array<Any?>): Any? =
        createInstanceInternal(target, paramCount, params)

    private fun createInstanceInternal(target: Any?, paramCount: Int, params: Array<Any?>?): Any? {
        val cls = targetClass(target) ?: return null
        val ctor = cls.declaredConstructors.firstOrNull { c ->
            c.parameterCount == paramCount && (params == null || c.parameterCount == params.size)
        }?.apply { isAccessible = true } ?: return null
        return runCatching { ctor.newInstance(*(params ?: emptyArray())) }
            .getOrElse {
                Logger.e("[$pluginId] createInstance 失败", it)
                null
            }
    }

    fun getField(target: Any?, name: String): Any? {
        if (target == null) return null
        return Reflect.getField(target, name)
    }

    fun setField(target: Any?, name: String, value: Any?) {
        if (target == null) return
        Reflect.setField(target, name, value)
    }

    // ===== 第十批:开放 SQL(只读逃生舱,校验在 WeChatOpenDb) =====

    /** 脚本传来的参数(List/数组/单值)→ 字符串数组,给 SQL 占位符绑定用。 */
    private fun toStringArray(args: Any?): Array<String> = when (args) {
        null -> emptyArray()
        is Array<*> -> Array(args.size) { args[it]?.toString() ?: "" }
        is List<*> -> Array(args.size) { args[it]?.toString() ?: "" }
        else -> arrayOf(args.toString())
    }

    /** 脚本传来的集合(List/数组/单值)→ 字符串列表。 */
    private fun toStringList(v: Any?): List<String> = when (v) {
        null -> emptyList()
        is Array<*> -> v.map { it?.toString() ?: "" }
        is List<*> -> v.map { it?.toString() ?: "" }
        else -> listOf(v.toString())
    }

    fun querySql(sql: String): List<Map<String, Any?>> =
        WeChatOpenDb.queryMain(sql, emptyArray())

    fun querySql(sql: String, args: Any?): List<Map<String, Any?>> =
        WeChatOpenDb.queryMain(sql, toStringArray(args))

    fun querySnsSql(sql: String): List<Map<String, Any?>> =
        WeChatOpenDb.querySns(sql, emptyArray())

    fun querySnsSql(sql: String, args: Any?): List<Map<String, Any?>> =
        WeChatOpenDb.querySns(sql, toStringArray(args))

    // ===== 第十批:联系人扩展(只读查询,走 DbCapture) =====

    fun contactExists(wxid: String): Boolean = WeChatContacts.contactExists(wxid)

    fun getContactType(wxid: String): Int = WeChatContacts.getContactType(wxid)

    fun isFriend(wxid: String): Boolean = WeChatContacts.isFriend(wxid)

    fun isBlacklisted(wxid: String): Boolean = WeChatContacts.isBlacklisted(wxid)

    fun getAlias(wxid: String): String = WeChatContacts.getAlias(wxid)

    fun getWxidByAlias(alias: String): String = WeChatContacts.getWxidByAlias(alias)

    fun getWxidByNickname(nickname: String): String =
        WeChatContacts.getWxidByNickname(nickname)

    fun getContactLabelNames(wxid: String): List<String> =
        WeChatContacts.getContactLabelNames(wxid)

    fun getLabelMemberCount(labelId: String): Int =
        WeChatContacts.getLabelMemberCount(labelId)

    fun getGroupCount(): Int = WeChatContacts.getGroupCount()

    fun getOfficialCount(): Int = WeChatContacts.getOfficialCount()

    fun getGroupOwner(roomId: String): String = WeChatContacts.getGroupOwner(roomId)

    fun isGroupOwner(roomId: String, wxid: String): Boolean =
        WeChatContacts.isGroupOwner(roomId, wxid)

    fun getGroupsOfMember(wxid: String): List<String> =
        WeChatContacts.getGroupsOfMember(wxid)

    fun getCommonGroups(wxid: String): List<String> =
        WeChatContacts.getCommonGroups(wxid)

    fun getGroupMemberDisplayNames(roomId: String): Map<String, String> =
        WeChatContacts.getGroupMemberDisplayNames(roomId)

    fun searchGroups(keyword: String): List<GroupInfo> =
        WeChatContacts.searchGroups(keyword)

    fun getFriendRequestCount(): Int = WeChatContacts.getFriendRequestCount()

    // ===== 第十批:消息只读查询(message 表,走 DbCapture) =====

    fun countMessages(talker: String): Int = WeChatMsgQuery.countMessages(talker)

    fun countAllMessages(): Int = WeChatMsgQuery.countAllMessages()

    fun countMessagesByType(talker: String, type: Int): Int =
        WeChatMsgQuery.countMessagesByType(talker, type)

    fun countMessagesToday(): Int = WeChatMsgQuery.countMessagesToday()

    fun searchMessages(keyword: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.searchMessages(keyword, limit)

    fun searchMessagesInTalker(
        talker: String,
        keyword: String,
        limit: Int
    ): List<MsgInfoBean> = WeChatMsgQuery.searchMessagesInTalker(talker, keyword, limit)

    fun getMessagesByType(talker: String, type: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getMessagesByType(talker, type, limit)

    fun getMessagesBetween(
        talker: String,
        startMs: Long,
        endMs: Long,
        limit: Int
    ): List<MsgInfoBean> = WeChatMsgQuery.getMessagesBetween(talker, startMs, endMs, limit)

    fun getLatestMessage(talker: String): MsgInfoBean? =
        WeChatMsgQuery.getLatestMessage(talker)

    fun getMessagesAfter(talker: String, msgId: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getMessagesAfter(talker, msgId, limit)

    fun getImageMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getImageMessages(talker, limit)

    fun getVideoMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getVideoMessages(talker, limit)

    fun getVoiceMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getVoiceMessages(talker, limit)

    fun getSystemMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgQuery.getSystemMessages(talker, limit)

    fun getMsgImgPath(msgId: Long): String = WeChatMsgQuery.getMsgImgPath(msgId)

    // ===== 第十批:朋友圈扩展(SNS 独立库只读查询) =====

    fun getSnsListByUser(userName: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsQuery.getSnsListByUser(userName, limit)

    fun getSnsCount(): Int = WeChatSnsQuery.getSnsCount()

    fun getSnsCountByUser(userName: String): Int =
        WeChatSnsQuery.getSnsCountByUser(userName)

    fun getSnsCommentCount(snsId: Long): Int = WeChatSnsQuery.getSnsCommentCount(snsId)

    fun getSnsComments(snsId: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsQuery.getSnsComments(snsId, limit)

    fun getSnsAuthorList(limit: Int): List<String> =
        WeChatSnsQuery.getSnsAuthorList(limit)

    fun getSnsSince(sinceSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsQuery.getSnsSince(sinceSec, limit)

    // ===== 第十一批:朋友圈防删除归档 + 媒体解析(WeChatSnsGuard / WeChatSnsMedia) =====
    // ===== 第十二批:演进为 WA 式全量缓存(已删除视图改为从缓存筛 deleted,语义不变) =====

    /** getDeletedSnsList(limit):已删除朋友圈(按删除时间新→旧,行口径同 getSnsList,多 deleted/deletedAt)。 */
    fun getDeletedSnsList(limit: Int): List<Map<String, Any?>> =
        WeChatSnsGuard.deletedSnsList(limit)

    /** getDeletedSnsById(snsId):一条已删除朋友圈;没有(或没被删)返回 null。 */
    fun getDeletedSnsById(snsId: Long): Map<String, Any?>? =
        WeChatSnsGuard.deletedSnsById(snsId)

    /** getDeletedSnsComments(snsId):某条朋友圈下已删除的评论(含 contentText 解出的评论文本)。 */
    fun getDeletedSnsComments(snsId: Long): List<Map<String, Any?>> =
        WeChatSnsGuard.deletedSnsComments(snsId)

    /** clearDeletedSns():只清缓存里的已删除条目(动态+评论),未删缓存保留;清全部用 clearSnsCache()。 */
    fun clearDeletedSns(): Boolean = WeChatSnsGuard.clearDeleted()

    /** setSnsArchiveEnabled(b):朋友圈缓存总开关(关=既不缓存也不归档,删除回调照常分发)。 */
    fun setSnsArchiveEnabled(enabled: Boolean) =
        WeChatSnsGuard.setArchiveEnabled(enabled)

    /** isSnsArchiveEnabled():缓存开关当前状态(默认开)。 */
    fun isSnsArchiveEnabled(): Boolean = WeChatSnsGuard.isArchiveEnabled()

    /** 一条朋友圈的 content 原始字节:活行 → 宿主缓存(第十二批;旧归档已并入缓存,不再单独查)。 */
    private fun snsContentBytes(snsId: Long): Pair<ByteArray, Boolean>? {
        WeChatSnsQuery.getSnsContentBytes(snsId)?.let { return it to false }
        WeChatSnsGuard.cachedContentBytes(snsId)?.let { return it }
        return null
    }

    /**
     * getSnsMediaList(snsId):从 TimeLineObject protobuf 解出的媒体
     * 数组(id/type/url/thumbUrl/宽高/实况标记;字段证据见
     * WeChatSnsMedia)。活行与缓存(含已删除)都可解;无此条/无媒体返回空。
     */
    fun getSnsMediaList(snsId: Long): List<Map<String, Any?>> {
        val (bytes, _) = snsContentBytes(snsId) ?: return emptyList()
        return WeChatSnsMedia.parseMediaList(bytes)
    }

    /**
     * getSnsDetail(snsId):解析后的朋友圈详情——text(正文)/
     * contentType/userName/createTime/title/description/media,
     * 附 snsId 与 deleted(该条是否已被删除)。来源优先序:
     * 微信活行 → 宿主缓存(第十二批起未删帖子也能走缓存兜底)。
     * 解析不出返回 null。
     */
    fun getSnsDetail(snsId: Long): Map<String, Any?>? {
        val (bytes, deleted) = snsContentBytes(snsId) ?: return null
        val detail = WeChatSnsMedia.parseTimeline(bytes) ?: return null
        val out = LinkedHashMap<String, Any?>(detail)
        out["snsId"] = snsId
        out["deleted"] = deleted
        return out
    }

    // ===== 第十二批:朋友圈全量缓存(WA 式,WeChatSnsGuard) =====

    /** getCachedSnsList(limit):全部缓存帖子(createTime 新→旧),每条带 deleted 标记与解出的 text/mediaCount。 */
    fun getCachedSnsList(limit: Int): List<Map<String, Any?>> =
        WeChatSnsGuard.cachedSnsList(limit)

    /** getCachedSnsById(snsId):缓存里的一条帖子(删没删都算);没有返回 null。 */
    fun getCachedSnsById(snsId: Long): Map<String, Any?>? =
        WeChatSnsGuard.cachedSnsById(snsId)

    /** getCachedSnsCount():缓存帖子总数(只计动态,不含评论)。 */
    fun getCachedSnsCount(): Int = WeChatSnsGuard.cachedSnsCount()

    /** clearSnsCache():清空整个朋友圈缓存(帖子+评论,含已删除条目);只清已删除用 clearDeletedSns()。 */
    fun clearSnsCache(): Boolean = WeChatSnsGuard.clearCache()

    // ===== 第十批:会话状态扩展(只读) =====

    fun getMuteUnreadTotal(): Int = WeChatConversationState.getMuteUnreadTotal()

    fun getUnreadConversationCount(): Int =
        WeChatConversationState.getUnreadConversationCount()

    fun getTotalConversationCount(): Int =
        WeChatConversationState.getTotalConversationCount()

    fun getAtMeConversationList(): List<String> =
        WeChatConversationState.getAtMeConversationList()

    fun getConversationLastTime(talker: String): Long =
        WeChatConversationState.getConversationLastTime(talker)

    fun getDndConversationList(): List<String> =
        WeChatConversationState.getDndConversationList()

    // ===== 第十批:系统/进程扩展 + Intent 逃生舱 =====

    fun getScreenWidthPx(): Int = WeChatSystemExt.getScreenWidthPx()

    fun getScreenHeightPx(): Int = WeChatSystemExt.getScreenHeightPx()

    fun getScreenDensity(): Float = WeChatSystemExt.getScreenDensity()

    fun getScreenDpi(): Int = WeChatSystemExt.getScreenDpi()

    fun getLocaleLanguage(): String = WeChatSystemExt.getLocaleLanguage()

    fun getTimeZoneId(): String = WeChatSystemExt.getTimeZoneId()

    fun isPackageInstalled(pkg: String): Boolean =
        WeChatSystemExt.isPackageInstalled(pkg)

    fun getWeChatVersionCode(): Int = WeChatSystemExt.getWeChatVersionCode()

    fun getTotalMemoryBytes(): Long = WeChatSystemExt.getTotalMemoryBytes()

    fun getAvailableMemoryBytes(): Long = WeChatSystemExt.getAvailableMemoryBytes()

    fun getStorageTotalBytes(): Long = WeChatSystemExt.getStorageTotalBytes()

    fun getStorageFreeBytes(): Long = WeChatSystemExt.getStorageFreeBytes()

    fun getBatteryTemperature(): Float = WeChatSystemExt.getBatteryTemperature()

    fun getBatteryVoltage(): Int = WeChatSystemExt.getBatteryVoltage()

    fun getUptimeMillis(): Long = WeChatSystemExt.getUptimeMillis()

    fun getProcessName(): String = WeChatSystemExt.getProcessName()

    fun isMainProcess(): Boolean = WeChatSystemExt.isMainProcess()

    fun getMyPid(): Int = WeChatSystemExt.getMyPid()

    /** 逃生舱:按类名在微信内启动任意 Activity(extras 走 Map 归一灌入)。 */
    fun startActivity(className: String, extras: Map<*, *>?): Boolean =
        WeChatSystemExt.startActivity(className, extras)

    /** 逃生舱:发任意 action 的 Intent(data 为 URI 字符串,可空)。 */
    fun sendIntent(action: String, data: String?, extras: Map<*, *>?): Boolean =
        WeChatSystemExt.sendIntent(action, data, extras)

    /** 逃生舱:打开任意 scheme(weixin:// / tel: / geo: 等)。 */
    fun openScheme(uri: String): Boolean = WeChatSystemExt.openScheme(uri)

    // ===== 第十批:纯工具箱(哈希/编解码/zip/图片/文件/JSON/时间) =====

    fun fileMd5(path: String): String = WeChatToolExt.fileMd5(path)

    fun fileSha1(path: String): String = WeChatToolExt.fileSha1(path)

    fun fileSha256(path: String): String = WeChatToolExt.fileSha256(path)

    fun textMd5(text: String): String = WeChatToolExt.textMd5(text)

    fun textSha1(text: String): String = WeChatToolExt.textSha1(text)

    fun textSha256(text: String): String = WeChatToolExt.textSha256(text)

    fun base64Encode(text: String): String = WeChatToolExt.base64Encode(text)

    fun base64Decode(text: String): String = WeChatToolExt.base64Decode(text)

    fun base64EncodeFile(path: String): String = WeChatToolExt.base64EncodeFile(path)

    fun urlEncode(text: String): String = WeChatToolExt.urlEncode(text)

    fun urlDecode(text: String): String = WeChatToolExt.urlDecode(text)

    fun zipFiles(paths: Any?, zipPath: String): Boolean =
        WeChatToolExt.zipFiles(toStringList(paths), zipPath)

    fun unzipFile(zipPath: String, destDir: String): Boolean =
        WeChatToolExt.unzipFile(zipPath, destDir)

    fun getImageSize(path: String): Map<String, Any?> =
        WeChatToolExt.getImageSize(path)

    fun compressImage(srcPath: String, dstPath: String, quality: Int): Boolean =
        WeChatToolExt.compressImage(srcPath, dstPath, quality)

    fun readTextFile(path: String): String = WeChatToolExt.readTextFile(path)

    fun writeTextFile(path: String, text: String): Boolean =
        WeChatToolExt.writeTextFile(path, text)

    fun appendTextFile(path: String, text: String): Boolean =
        WeChatToolExt.appendTextFile(path, text)

    fun fileExists(path: String): Boolean = WeChatToolExt.fileExists(path)

    fun isFile(path: String): Boolean = WeChatToolExt.isFile(path)

    fun isDirectory(path: String): Boolean = WeChatToolExt.isDirectory(path)

    fun getFileSize(path: String): Long = WeChatToolExt.getFileSize(path)

    fun getFileLastModified(path: String): Long =
        WeChatToolExt.getFileLastModified(path)

    fun deleteFile(path: String): Boolean = WeChatToolExt.deleteFile(path)

    fun listDir(path: String): List<String> = WeChatToolExt.listDir(path)

    fun copyFile(srcPath: String, dstPath: String): Boolean =
        WeChatToolExt.copyFile(srcPath, dstPath)

    fun moveFile(srcPath: String, dstPath: String): Boolean =
        WeChatToolExt.moveFile(srcPath, dstPath)

    fun createDirs(path: String): Boolean = WeChatToolExt.createDirs(path)

    fun getFileName(path: String): String = WeChatToolExt.getFileName(path)

    fun getFileExtension(path: String): String = WeChatToolExt.getFileExtension(path)

    fun parseJson(text: String): Map<String, Any?> = WeChatToolExt.parseJson(text)

    fun toJson(value: Any?): String = WeChatToolExt.toJsonText(value)

    fun formatTime(millis: Long): String =
        WeChatToolExt.formatTime(millis, "yyyy-MM-dd HH:mm:ss")

    fun formatTime(millis: Long, pattern: String): String =
        WeChatToolExt.formatTime(millis, pattern)

    fun randomUUID(): String = WeChatToolExt.randomUUID()

    fun getCurrentTimeMillis(): Long = WeChatToolExt.currentTimeMillis()

    // ===== 第十批:宿主协作(共享 KV / 广播 / 跨插件调用 / 自管理) =====

    /** 全局共享 KV 写入(所有插件可见;value 为 null 等价删除)。 */
    fun setSharedValue(key: String, value: Any?) =
        PluginHost.setSharedValue(key, value)

    fun getSharedValue(key: String): Any? = PluginHost.getSharedValue(key)

    fun removeSharedValue(key: String): Any? = PluginHost.removeSharedValue(key)

    fun getSharedKeys(): Set<String> = PluginHost.sharedKeys()

    fun clearSharedValues() = PluginHost.clearSharedValues()

    /** 向其他全部插件广播(onPluginBroadcast 回调接收)。 */
    fun broadcastToPlugins(action: String, data: Any?) =
        PluginHost.broadcastToPlugins(pluginId, action, data)

    /**
     * 调用另一个插件的全局方法并拿返回值。args 可传 List/数组/
     * 单值/null,桥内归一成实参数组;目标未加载或方法不存在返回 null。
     */
    fun callPluginMethod(targetId: String, method: String, args: Any?): Any? {
        val arr: Array<Any?> = when (args) {
            null -> emptyArray()
            is Array<*> -> Array(args.size) { args[it] }
            is List<*> -> Array(args.size) { args[it] }
            else -> arrayOf(args)
        }
        return PluginHost.callPluginMethod(targetId, method, arr)
    }

    /** 卸载本插件自己(脚本后续代码仍会跑完本次调用)。 */
    fun unloadSelf(): Boolean = runCatching {
        PluginHost.unloadPlugin(pluginId)
        true
    }.getOrDefault(false)

    /** 打开本插件自己的设置(等价于管理页点本插件的「设置」)。 */
    fun openPluginSettings(): Boolean = PluginHost.openSettings(pluginId)

    /** 模块版本(宿主写死,与发布版本对齐时改这里)。 */
    fun getModuleVersion(): String = "1.0.0"

    /** 是否群聊会话(@chatroom 后缀)。 */
    fun isChatroom(wxid: String): Boolean = wxid.endsWith("@chatroom")

    /** 是否公众号(gh_ 前缀)。 */
    fun isOfficialAccount(wxid: String): Boolean = wxid.startsWith("gh_")

    /** 是否登录账号自己。 */
    fun isSelfWxid(wxid: String): Boolean =
        wxid.isNotEmpty() && wxid == SelfInfo.wxId

    // ===== 第十三批:插件生态 / 宿主信息(桥内直写,非 core 委托) =====

    /** 当前 ApiBridge 对外函数总数(反射数 declaredMethods,排除合成方法)。 */
    fun getApiCount(): Int =
        javaClass.declaredMethods.count { !it.isSynthetic }

    /** 当前 ApiBridge 全部函数名(去重排序)。 */
    fun getApiNames(): List<String> =
        javaClass.declaredMethods.filter { !it.isSynthetic }
            .map { it.name }.distinct().sorted()

    /** API 批次版本(第十三批)。 */
    fun getApiVersion(): String = "13.0"

    /** 已安装插件总数(扫插件目录)。 */
    fun getPluginCount(): Int =
        runCatching { PluginScanner.scan().size }.getOrDefault(0)

    /** 全部插件 id(目录名)列表。 */
    fun getPluginIdList(): List<String> =
        runCatching { PluginScanner.scan().map { it.id } }.getOrDefault(emptyList())

    /** 按 id 查插件名(info.prop 的 name)。 */
    fun getPluginNameById(id: String): String =
        runCatching { PluginScanner.scan().firstOrNull { it.id == id }?.info?.name ?: "" }
            .getOrDefault("")

    /** 按 id 查插件版本。 */
    fun getPluginVersionById(id: String): String =
        runCatching { PluginScanner.scan().firstOrNull { it.id == id }?.info?.version ?: "" }
            .getOrDefault("")

    /** 按 id 查插件作者。 */
    fun getPluginAuthorById(id: String): String =
        runCatching { PluginScanner.scan().firstOrNull { it.id == id }?.info?.author ?: "" }
            .getOrDefault("")

    /** 按 id 查插件 updateTime(YYYYMMDD)。 */
    fun getPluginUpdateTimeById(id: String): String =
        runCatching { PluginScanner.scan().firstOrNull { it.id == id }?.info?.updateTime ?: "" }
            .getOrDefault("")

    /** 插件是否已安装。 */
    fun isPluginInstalled(id: String): Boolean =
        runCatching { PluginScanner.scan().any { it.id == id } }.getOrDefault(false)

    /** 插件是否启用。 */
    fun isPluginEnabledById(id: String): Boolean =
        runCatching { PluginScanner.scan().firstOrNull { it.id == id }?.enabled ?: false }
            .getOrDefault(false)

    /** 插件是否带设置面板(扫描期源码判定)。 */
    fun pluginHasSettingsPanel(id: String): Boolean =
        runCatching {
            PluginScanner.scan().firstOrNull { it.id == id }?.hasSettingsPanel ?: false
        }.getOrDefault(false)

    /** 插件是否声明整页界面(扫描期源码判定)。 */
    fun pluginHasPage(id: String): Boolean =
        runCatching {
            PluginScanner.scan().firstOrNull { it.id == id }?.hasPageMethod ?: false
        }.getOrDefault(false)

    /** 本插件自己的名称。 */
    fun getCurrentPluginName(): String =
        runCatching { PluginScanner.scan().firstOrNull { it.id == pluginId }?.info?.name ?: "" }
            .getOrDefault("")

    /** 本插件自己的版本。 */
    fun getCurrentPluginVersion(): String =
        runCatching { PluginScanner.scan().firstOrNull { it.id == pluginId }?.info?.version ?: "" }
            .getOrDefault("")

    /** 本插件自己的作者。 */
    fun getCurrentPluginAuthor(): String =
        runCatching { PluginScanner.scan().firstOrNull { it.id == pluginId }?.info?.author ?: "" }
            .getOrDefault("")

    /** 共享 KV 里以 prefix 开头的键列表。 */
    fun getSharedKeysWithPrefix(prefix: String): List<String> =
        PluginHost.sharedKeys().filter { it.startsWith(prefix) }

    /** 共享 KV 是否有某键。 */
    fun hasSharedKey(key: String): Boolean = PluginHost.sharedKeys().contains(key)

    /** 共享 KV 键总数。 */
    fun getSharedCount(): Int = PluginHost.sharedKeys().size

    /** 批量写共享 KV。 */
    fun setSharedMap(map: Map<String, Any?>): Boolean {
        map.forEach { (k, v) -> PluginHost.setSharedValue(k, v) }
        return true
    }

    /** 当前前台 Activity 全类名(取不到空串)。 */
    fun getForegroundActivityClass(): String =
        runCatching { PluginHost.resolveTopActivity()?.javaClass?.name ?: "" }.getOrDefault("")

    /** 当前前台 Activity 简单类名。 */
    fun getForegroundActivitySimpleName(): String =
        runCatching { PluginHost.resolveTopActivity()?.javaClass?.simpleName ?: "" }
            .getOrDefault("")

    /** 当前前台 Activity 所在包名。 */
    fun getForegroundPackageName(): String =
        runCatching { PluginHost.resolveTopActivity()?.packageName ?: "" }.getOrDefault("")

    /** 带自定义 id 发通知(同 id 再发会更新那条)。 */
    fun notifyWithId(id: Int, title: String, text: String): Boolean = runCatching {
        val ctx = app() ?: return false
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "webox_plugin_$pluginId"
        nm.createNotificationChannel(
            NotificationChannel(channelId, "WeBox 插件 $pluginId", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val notification = android.app.Notification.Builder(ctx, channelId)
            .setContentTitle("[$pluginId] $title")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .build()
        nm.notify(id, notification)
        true
    }.getOrDefault(false)

    /** 按 id 取消一条通知。 */
    fun cancelNotificationById(id: Int): Boolean = runCatching {
        val ctx = app() ?: return false
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id)
        true
    }.getOrDefault(false)

    /** 取消全部通知(系统级,含微信自己的,慎用)。 */
    fun cancelAllNotifications(): Boolean = runCatching {
        val ctx = app() ?: return false
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
        true
    }.getOrDefault(false)

    /** 剪贴板是否有文本。 */
    fun hasClipboardText(): Boolean = getClipboardText().isNotEmpty()

    /** 清空剪贴板(写空文本)。 */
    fun clearClipboardText(): Boolean = setClipboardText("")

    /** 按模式震动(pattern 为时长序列毫秒,repeat=-1 不循环)。 */
    fun vibratePattern(pattern: List<Long>, repeat: Int): Boolean = runCatching {
        val ctx = app() ?: return false
        val vibrator = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            ?: return false
        vibrator.vibrate(
            android.os.VibrationEffect.createWaveform(pattern.toLongArray(), repeat)
        )
        true
    }.getOrDefault(false)

    /** 停止当前震动。 */
    fun cancelVibrate(): Boolean = runCatching {
        val ctx = app() ?: return false
        (ctx.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator)?.cancel()
        true
    }.getOrDefault(false)

    /** 设备是否有震动马达。 */
    fun hasVibrator(): Boolean = runCatching {
        val ctx = app() ?: return false
        (ctx.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator)
            ?.hasVibrator() ?: false
    }.getOrDefault(false)

    /** 长 Toast(无插件前缀)。 */
    fun showLongToast(text: String): Boolean {
        if (text.isEmpty()) return false
        val ctx = app() ?: return false
        mainHandler.post {
            runCatching { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() }
        }
        return true
    }

    // ===== 第十三批:core 委托(生成,按域分节见 docs/API.md) =====
    fun getMsgType(msgId: Long): Int =
        WeChatMsgFields.msgType(msgId)

    fun getMsgTalker(msgId: Long): String =
        WeChatMsgFields.msgTalker(msgId)

    fun getMsgSender(msgId: Long): String =
        WeChatMsgFields.msgSender(msgId)

    fun getMsgContent(msgId: Long): String =
        WeChatMsgFields.msgContent(msgId)

    fun getMsgRawContent(msgId: Long): String =
        WeChatMsgFields.msgRawContent(msgId)

    fun getMsgCreateTime(msgId: Long): Long =
        WeChatMsgFields.msgCreateTime(msgId)

    fun getMsgIsSend(msgId: Long): Boolean =
        WeChatMsgFields.msgIsSend(msgId)

    fun getMsgSvrId(msgId: Long): Long =
        WeChatMsgFields.msgSvrId(msgId)

    fun getMsgSourceById(msgId: Long): String =
        WeChatMsgFields.msgSource(msgId)

    fun getMsgAtUsers(msgId: Long): List<String> =
        WeChatMsgFields.msgAtUsers(msgId)

    fun getMsgIdBySvrId(svrId: Long): Long =
        WeChatMsgFields.msgIdBySvrId(svrId)

    fun getMsgTypeBySvrId(svrId: Long): Int =
        WeChatMsgFields.msgTypeBySvr(svrId)

    fun getMsgTalkerBySvrId(svrId: Long): String =
        WeChatMsgFields.msgTalkerBySvr(svrId)

    fun getMsgSenderBySvrId(svrId: Long): String =
        WeChatMsgFields.msgSenderBySvr(svrId)

    fun getMsgContentBySvrId(svrId: Long): String =
        WeChatMsgFields.msgContentBySvr(svrId)

    fun getMsgCreateTimeBySvrId(svrId: Long): Long =
        WeChatMsgFields.msgCreateTimeBySvr(svrId)

    fun getMsgIsSendBySvrId(svrId: Long): Boolean =
        WeChatMsgFields.msgIsSendBySvr(svrId)

    fun isMsgText(msgId: Long): Boolean =
        WeChatMsgFields.isTextMsg(msgId)

    fun isMsgImage(msgId: Long): Boolean =
        WeChatMsgFields.isImageMsg(msgId)

    fun isMsgVoice(msgId: Long): Boolean =
        WeChatMsgFields.isVoiceMsg(msgId)

    fun isMsgVideo(msgId: Long): Boolean =
        WeChatMsgFields.isVideoMsg(msgId)

    fun isMsgEmoji(msgId: Long): Boolean =
        WeChatMsgFields.isEmojiMsg(msgId)

    fun isMsgApp(msgId: Long): Boolean =
        WeChatMsgFields.isAppMsg(msgId)

    fun isMsgSystem(msgId: Long): Boolean =
        WeChatMsgFields.isSystemMsg(msgId)

    fun isMsgQuote(msgId: Long): Boolean =
        WeChatMsgFields.isQuoteMsg(msgId)

    fun isMsgPat(msgId: Long): Boolean =
        WeChatMsgFields.isPatMsg(msgId)

    fun isMsgFile(msgId: Long): Boolean =
        WeChatMsgFields.isFileMsg(msgId)

    fun isMsgRecalled(msgId: Long): Boolean =
        WeChatMsgFields.isRecalledMsg(msgId)

    fun isMsgAtMe(msgId: Long): Boolean =
        WeChatMsgFields.isAtMeMsg(msgId)

    fun isMsgGroupChat(msgId: Long): Boolean =
        WeChatMsgFields.isGroupMsg(msgId)

    fun isMsgLink(msgId: Long): Boolean =
        WeChatMsgFields.isLinkMsg(msgId)

    fun isMsgTransfer(msgId: Long): Boolean =
        WeChatMsgFields.isTransferMsg(msgId)

    fun isMsgRedPacket(msgId: Long): Boolean =
        WeChatMsgFields.isRedPacketMsg(msgId)

    fun isMsgLocation(msgId: Long): Boolean =
        WeChatMsgFields.isLocationMsg(msgId)

    fun isMsgShareCard(msgId: Long): Boolean =
        WeChatMsgFields.isShareCardMsg(msgId)

    fun getMsgImageMd5(msgId: Long): String =
        WeChatMsgFields.msgImageMd5(msgId)

    fun getMsgImageBigUrl(msgId: Long): String =
        WeChatMsgFields.msgImageBigUrl(msgId)

    fun getMsgImageMidUrl(msgId: Long): String =
        WeChatMsgFields.msgImageMidUrl(msgId)

    fun getMsgImageThumbUrl(msgId: Long): String =
        WeChatMsgFields.msgImageThumbUrl(msgId)

    fun getMsgImageKey(msgId: Long): String =
        WeChatMsgFields.msgImageKey(msgId)

    fun getMsgFileTitle(msgId: Long): String =
        WeChatMsgFields.msgFileTitle(msgId)

    fun getMsgFileSize(msgId: Long): Long =
        WeChatMsgFields.msgFileSize(msgId)

    fun getMsgFileExt(msgId: Long): String =
        WeChatMsgFields.msgFileExt(msgId)

    fun getMsgFileMd5(msgId: Long): String =
        WeChatMsgFields.msgFileMd5(msgId)

    fun getMsgFileUrl(msgId: Long): String =
        WeChatMsgFields.msgFileUrl(msgId)

    fun getMsgFileKey(msgId: Long): String =
        WeChatMsgFields.msgFileKey(msgId)

    fun getMsgQuoteTitle(msgId: Long): String =
        WeChatMsgFields.msgQuoteTitle(msgId)

    fun getMsgQuoteContent(msgId: Long): String =
        WeChatMsgFields.msgQuoteContent(msgId)

    fun getMsgQuoteSender(msgId: Long): String =
        WeChatMsgFields.msgQuoteSender(msgId)

    fun getMsgQuoteDisplayName(msgId: Long): String =
        WeChatMsgFields.msgQuoteDisplayName(msgId)

    fun getMsgQuoteType(msgId: Long): Int =
        WeChatMsgFields.msgQuoteType(msgId)

    fun getMsgPatFromUser(msgId: Long): String =
        WeChatMsgFields.msgPatFromUser(msgId)

    fun getMsgPatTargetUser(msgId: Long): String =
        WeChatMsgFields.msgPatTargetUser(msgId)

    fun getMsgPatTemplate(msgId: Long): String =
        WeChatMsgFields.msgPatTemplate(msgId)

    fun getMsgPatTime(msgId: Long): Long =
        WeChatMsgFields.msgPatTime(msgId)

    fun getMsgAppTitle(msgId: Long): String =
        WeChatMsgFields.msgAppTitle(msgId)

    fun getMsgAppDesc(msgId: Long): String =
        WeChatMsgFields.msgAppDesc(msgId)

    fun getMsgAppUrl(msgId: Long): String =
        WeChatMsgFields.msgAppUrl(msgId)

    fun getMsgAppType(msgId: Long): Int =
        WeChatMsgFields.msgAppType(msgId)

    fun getMsgAppSourceName(msgId: Long): String =
        WeChatMsgFields.msgAppSourceName(msgId)

    fun getMsgLocationX(msgId: Long): String =
        WeChatMsgFields.msgLocationX(msgId)

    fun getMsgLocationY(msgId: Long): String =
        WeChatMsgFields.msgLocationY(msgId)

    fun getMsgLocationLabel(msgId: Long): String =
        WeChatMsgFields.msgLocationLabel(msgId)

    fun getMsgLocationPoiName(msgId: Long): String =
        WeChatMsgFields.msgLocationPoiName(msgId)

    fun getMsgLocationScale(msgId: Long): String =
        WeChatMsgFields.msgLocationScale(msgId)

    fun getMsgVoiceLengthMs(msgId: Long): Long =
        WeChatMsgFields.msgVoiceLengthMs(msgId)

    fun getMessageMap(msgId: Long): Map<String, Any?>? =
        WeChatMsgFields.messageMap(msgId)

    fun getMessageMapBySvrId(svrId: Long): Map<String, Any?>? =
        WeChatMsgFields.messageMapBySvr(svrId)

    fun getMsgField(msgId: Long, field: String): Any? =
        WeChatMsgFields.msgField(msgId, field)

    fun countTextMessages(talker: String): Int =
        WeChatMsgStats.countTextMessages(talker)

    fun countImageMessages(talker: String): Int =
        WeChatMsgStats.countImageMessages(talker)

    fun countVoiceMessages(talker: String): Int =
        WeChatMsgStats.countVoiceMessages(talker)

    fun countVideoMessages(talker: String): Int =
        WeChatMsgStats.countVideoMessages(talker)

    fun countEmojiMessages(talker: String): Int =
        WeChatMsgStats.countEmojiMessages(talker)

    fun countAppMessages(talker: String): Int =
        WeChatMsgStats.countAppMessages(talker)

    fun countLocationMessages(talker: String): Int =
        WeChatMsgStats.countLocationMessages(talker)

    fun countShareCardMessages(talker: String): Int =
        WeChatMsgStats.countShareCardMessages(talker)

    fun countVoipMessages(talker: String): Int =
        WeChatMsgStats.countVoipMessages(talker)

    fun countSystemMessages(talker: String): Int =
        WeChatMsgStats.countSystemMessages(talker)

    fun countTransferMessages(talker: String): Int =
        WeChatMsgStats.countTransferMessages(talker)

    fun countRedPacketMessages(talker: String): Int =
        WeChatMsgStats.countRedPacketMessages(talker)

    fun countAllTextMessages(): Int =
        WeChatMsgStats.countAllTextMessages()

    fun countAllImageMessages(): Int =
        WeChatMsgStats.countAllImageMessages()

    fun countAllVoiceMessages(): Int =
        WeChatMsgStats.countAllVoiceMessages()

    fun countAllVideoMessages(): Int =
        WeChatMsgStats.countAllVideoMessages()

    fun countAllEmojiMessages(): Int =
        WeChatMsgStats.countAllEmojiMessages()

    fun countAllAppMessages(): Int =
        WeChatMsgStats.countAllAppMessages()

    fun countAllSystemMessages(): Int =
        WeChatMsgStats.countAllSystemMessages()

    fun countAllMessagesByType(type: Int): Int =
        WeChatMsgStats.countAllMessagesByType(type)

    fun countGroupMessages(): Int =
        WeChatMsgStats.countGroupMessages()

    fun countPrivateMessages(): Int =
        WeChatMsgStats.countPrivateMessages()

    fun countOfficialMessages(): Int =
        WeChatMsgStats.countOfficialMessages()

    fun countSentMessages(): Int =
        WeChatMsgStats.countSentMessages()

    fun countReceivedMessages(): Int =
        WeChatMsgStats.countReceivedMessages()

    fun getTextMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getTextMessages(talker, limit)

    fun getEmojiMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getEmojiMessages(talker, limit)

    fun getAppMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAppMessages(talker, limit)

    fun getLocationMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getLocationMessages(talker, limit)

    fun getShareCardMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getShareCardMessages(talker, limit)

    fun getVoipMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getVoipMessages(talker, limit)

    fun getAllTextMessages(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllTextMessages(limit)

    fun getAllImageMessages(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllImageMessages(limit)

    fun getAllVideoMessages(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllVideoMessages(limit)

    fun getAllVoiceMessages(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllVoiceMessages(limit)

    fun getAllAppMessages(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllAppMessages(limit)

    fun getAllEmojiMessages(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllEmojiMessages(limit)

    fun getAllSystemMessages(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllSystemMessages(limit)

    fun getAllMessagesByType(type: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllMessagesByType(type, limit)

    fun getMessagesByTypes(talker: String, typesCsv: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesByTypes(talker, typesCsv, limit)

    fun countMessagesByTypes(talker: String, typesCsv: String): Int =
        WeChatMsgStats.countMessagesByTypes(talker, typesCsv)

    fun countMessagesBySender(talker: String, wxid: String): Int =
        WeChatMsgStats.countMessagesBySender(talker, wxid)

    fun getMessagesBySender(talker: String, wxid: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesBySender(talker, wxid, limit)

    fun countMyMessages(talker: String): Int =
        WeChatMsgStats.countMyMessages(talker)

    fun countTheirMessages(talker: String): Int =
        WeChatMsgStats.countTheirMessages(talker)

    fun getMyMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMyMessages(talker, limit)

    fun getTheirMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getTheirMessages(talker, limit)

    fun countMessagesYesterday(): Int =
        WeChatMsgStats.countMessagesYesterday()

    fun countMessagesYesterdayIn(talker: String): Int =
        WeChatMsgStats.countMessagesYesterdayIn(talker)

    fun countMessagesThisWeek(): Int =
        WeChatMsgStats.countMessagesThisWeek()

    fun countMessagesThisWeekIn(talker: String): Int =
        WeChatMsgStats.countMessagesThisWeekIn(talker)

    fun countMessagesThisMonth(): Int =
        WeChatMsgStats.countMessagesThisMonth()

    fun countMessagesThisMonthIn(talker: String): Int =
        WeChatMsgStats.countMessagesThisMonthIn(talker)

    fun countMessagesLastDays(days: Int): Int =
        WeChatMsgStats.countMessagesLastDays(days)

    fun countMessagesLastDaysIn(talker: String, days: Int): Int =
        WeChatMsgStats.countMessagesLastDaysIn(talker, days)

    fun countMessagesSince(sinceMs: Long): Int =
        WeChatMsgStats.countMessagesSince(sinceMs)

    fun countMessagesSinceIn(talker: String, sinceMs: Long): Int =
        WeChatMsgStats.countMessagesSinceIn(talker, sinceMs)

    fun countMessagesBetweenAll(startMs: Long, endMs: Long): Int =
        WeChatMsgStats.countMessagesBetweenAll(startMs, endMs)

    fun getMessagesTodayList(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesTodayList(talker, limit)

    fun getAllMessagesToday(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllMessagesToday(limit)

    fun getMessagesYesterdayList(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesYesterdayList(talker, limit)

    fun getAllMessagesYesterday(limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllMessagesYesterday(limit)

    fun getMessagesThisWeekList(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesThisWeekList(talker, limit)

    fun getMessagesThisMonthList(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesThisMonthList(talker, limit)

    fun getAllMessagesSince(sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllMessagesSince(sinceMs, limit)

    fun getAllMessagesBetween(startMs: Long, endMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getAllMessagesBetween(startMs, endMs, limit)

    fun getMessagesBefore(talker: String, beforeMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesBefore(talker, beforeMs, limit)

    fun getMessagesSinceIn(talker: String, sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesSinceIn(talker, sinceMs, limit)

    fun getMessagesOnDate(talker: String, dateStr: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesOnDate(talker, dateStr, limit)

    fun countMessagesOnDate(talker: String, dateStr: String): Int =
        WeChatMsgStats.countMessagesOnDate(talker, dateStr)

    fun countKeywordMessages(keyword: String): Int =
        WeChatMsgStats.countKeywordMessages(keyword)

    fun countKeywordMessagesIn(talker: String, keyword: String): Int =
        WeChatMsgStats.countKeywordMessagesIn(talker, keyword)

    fun searchMessagesSince(keyword: String, sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.searchMessagesSince(keyword, sinceMs, limit)

    fun searchMessagesBetween(keyword: String, startMs: Long, endMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.searchMessagesBetween(keyword, startMs, endMs, limit)

    fun searchMessagesInTalkerBetween(talker: String, keyword: String, startMs: Long, endMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.searchMessagesInTalkerBetween(talker, keyword, startMs, endMs, limit)

    fun getKeywordTopTalkers(keyword: String, limit: Int): List<Map<String, Any?>> =
        WeChatMsgStats.getKeywordTopTalkers(keyword, limit)

    fun searchMessagesByRegex(talker: String, regex: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.searchMessagesByRegex(talker, regex, limit)

    fun getMessagesAround(talker: String, msgId: Long, before: Int, after: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesAround(talker, msgId, before, after)

    fun getFirstMessage(talker: String): MsgInfoBean? =
        WeChatMsgStats.getFirstMessage(talker)

    fun getFirstMessageTime(talker: String): Long =
        WeChatMsgStats.getFirstMessageTime(talker)

    fun getLastMessageTime(talker: String): Long =
        WeChatMsgStats.getLastMessageTime(talker)

    fun getEarliestMessage(): MsgInfoBean? =
        WeChatMsgStats.getEarliestMessage()

    fun getLatestMessageAll(): MsgInfoBean? =
        WeChatMsgStats.getLatestMessageAll()

    fun getRandomMessage(talker: String): MsgInfoBean? =
        WeChatMsgStats.getRandomMessage(talker)

    fun getLongestMessage(talker: String): MsgInfoBean? =
        WeChatMsgStats.getLongestMessage(talker)

    fun getMessageCountByDay(talker: String, days: Int): List<Map<String, Any?>> =
        WeChatMsgStats.getMessageCountByDay(talker, days)

    fun getMessageCountByMonth(talker: String): List<Map<String, Any?>> =
        WeChatMsgStats.getMessageCountByMonth(talker)

    fun getMessageCountByHour(talker: String): List<Map<String, Any?>> =
        WeChatMsgStats.getMessageCountByHour(talker)

    fun countMessagesByHour(talker: String, hour: Int): Int =
        WeChatMsgStats.countMessagesByHour(talker, hour)

    fun getMessagesByHour(talker: String, hour: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgStats.getMessagesByHour(talker, hour, limit)

    fun getBusiestHour(talker: String): Int =
        WeChatMsgStats.getBusiestHour(talker)

    fun getTopTalkers(limit: Int): List<Map<String, Any?>> =
        WeChatMsgStats.getTopTalkers(limit)

    fun getTopGroupTalkers(limit: Int): List<Map<String, Any?>> =
        WeChatMsgStats.getTopGroupTalkers(limit)

    fun getTopPrivateTalkers(limit: Int): List<Map<String, Any?>> =
        WeChatMsgStats.getTopPrivateTalkers(limit)

    fun getMostActiveTalker(): String =
        WeChatMsgStats.getMostActiveTalker()

    fun getGroupTopSpeakers(roomId: String, limit: Int): List<Map<String, Any?>> =
        WeChatMsgStats.getGroupTopSpeakers(roomId, limit)

    fun getGroupMemberMessageCount(roomId: String, wxid: String): Int =
        WeChatMsgStats.getGroupMemberMessageCount(roomId, wxid)

    fun getGroupActiveMemberCount(roomId: String, days: Int): Int =
        WeChatMsgStats.getGroupActiveMemberCount(roomId, days)

    fun getGroupSilentMembers(roomId: String, days: Int, limit: Int): List<String> =
        WeChatMsgStats.getGroupSilentMembers(roomId, days, limit)

    fun getChatSpanDays(talker: String): Int =
        WeChatMsgStats.getChatSpanDays(talker)

    fun getAvgMessagesPerDay(talker: String): Double =
        WeChatMsgStats.getAvgMessagesPerDay(talker)

    fun exportMessagesText(talker: String, limit: Int): String =
        WeChatMsgStats.exportMessagesText(talker, limit)

    fun getContactPyInitial(wxid: String): String =
        WeChatContactExt.contactPyInitial(wxid)

    fun getContactQuanPin(wxid: String): String =
        WeChatContactExt.contactQuanPin(wxid)

    fun getContactVerifyFlag(wxid: String): Int =
        WeChatContactExt.contactVerifyFlag(wxid)

    fun getContactLabelIds(wxid: String): String =
        WeChatContactExt.contactLabelIdsRaw(wxid)

    fun getContactLabelIdList(wxid: String): List<Int> =
        WeChatContactExt.contactLabelIdList(wxid)

    fun getContactEncryptWxid(wxid: String): String =
        WeChatContactExt.contactEncryptWxid(wxid)

    fun getContactAvatarBig(wxid: String): String =
        WeChatContactExt.contactAvatarBig(wxid)

    fun getContactField(wxid: String, field: String): Any? =
        WeChatContactExt.contactField(wxid, field)

    fun isVerifiedAccount(wxid: String): Boolean =
        WeChatContactExt.isVerifiedAccount(wxid)

    fun getFriendsWithRemark(limit: Int): List<FriendInfo> =
        WeChatContactExt.getFriendsWithRemark(limit)

    fun getFriendsWithoutRemark(limit: Int): List<FriendInfo> =
        WeChatContactExt.getFriendsWithoutRemark(limit)

    fun countFriendsWithRemark(): Int =
        WeChatContactExt.countFriendsWithRemark()

    fun countFriendsWithoutRemark(): Int =
        WeChatContactExt.countFriendsWithoutRemark()

    fun getFriendsByPyInitial(initial: String, limit: Int): List<FriendInfo> =
        WeChatContactExt.getFriendsByPyInitial(initial, limit)

    fun getContactsByPyInitial(initial: String, limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getContactsByPyInitial(initial, limit)

    fun countLabeledFriends(): Int =
        WeChatContactExt.countLabeledFriends()

    fun getVerifiedAccountList(limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getVerifiedAccountList(limit)

    fun getVerifiedAccountCount(): Int =
        WeChatContactExt.getVerifiedAccountCount()

    fun getOpenImContactList(limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getOpenImContactList(limit)

    fun getOpenImContactCount(): Int =
        WeChatContactExt.getOpenImContactCount()

    fun getDeletedContactList(limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getDeletedContactList(limit)

    fun getDeletedContactCount(): Int =
        WeChatContactExt.getDeletedContactCount()

    fun countBlacklisted(): Int =
        WeChatContactExt.countBlacklisted()

    fun getImChatroomList(): List<GroupInfo> =
        WeChatContactExt.getImChatroomList()

    fun getImChatroomCount(): Int =
        WeChatContactExt.getImChatroomCount()

    fun getLabelIdByName(name: String): Int =
        WeChatContactExt.getLabelIdByName(name)

    fun getLabelNameById(labelId: Int): String =
        WeChatContactExt.getLabelNameById(labelId)

    fun getAllLabelIds(): List<Int> =
        WeChatContactExt.getAllLabelIds()

    fun getLabelCount(): Int =
        WeChatContactExt.getLabelCount()

    fun getMostUsedLabel(): Map<String, Any?>? =
        WeChatContactExt.getMostUsedLabel()

    fun getFriendRequestList(limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getFriendRequestList(limit)

    fun getFriendRequestMessages(limit: Int): List<String> =
        WeChatContactExt.getFriendRequestMessages(limit)

    fun getGroupNotice(roomId: String): String =
        WeChatContactExt.groupNotice(roomId)

    fun getGroupNoticeEditor(roomId: String): String =
        WeChatContactExt.groupNoticeEditor(roomId)

    fun getGroupNoticeTime(roomId: String): Long =
        WeChatContactExt.groupNoticeTime(roomId)

    fun getGroupName(roomId: String): String =
        WeChatContactExt.groupName(roomId)

    fun getGroupOwnerName(roomId: String): String =
        WeChatContactExt.groupOwnerName(roomId)

    fun getGroupAvatarUrl(roomId: String): String =
        WeChatContactExt.groupAvatarUrl(roomId)

    fun getGroupsOwnedBy(wxid: String): List<GroupInfo> =
        WeChatContactExt.getGroupsOwnedBy(wxid)

    fun getMyOwnedGroups(): List<GroupInfo> =
        WeChatContactExt.getMyOwnedGroups()

    fun countGroupsOwnedBy(wxid: String): Int =
        WeChatContactExt.countGroupsOwnedBy(wxid)

    fun getBiggestGroup(): Map<String, Any?>? =
        WeChatContactExt.getBiggestGroup()

    fun getGroupTotalMembers(): Int =
        WeChatContactExt.getGroupTotalMembers()

    fun getAverageGroupSize(): Double =
        WeChatContactExt.getAverageGroupSize()

    fun isGroupMember(roomId: String, wxid: String): Boolean =
        WeChatContactExt.isGroupMember(roomId, wxid)

    fun getGroupMemberIndex(roomId: String, wxid: String): Int =
        WeChatContactExt.getGroupMemberIndex(roomId, wxid)

    fun getGroupMemberNickname(roomId: String, wxid: String): String =
        WeChatContactExt.groupMemberNickname(roomId, wxid)

    fun getGroupMemberRemark(roomId: String, wxid: String): String =
        WeChatContactExt.groupMemberRemark(roomId, wxid)

    fun getGroupMemberAvatarUrl(roomId: String, wxid: String): String =
        WeChatContactExt.groupMemberAvatarUrl(roomId, wxid)

    fun getGroupMemberInfo(roomId: String, wxid: String): Map<String, Any?>? =
        WeChatContactExt.getGroupMemberInfo(roomId, wxid)

    fun getGroupMembersInfo(roomId: String, limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getGroupMembersInfo(roomId, limit)

    fun getCommonGroupNames(wxid: String): List<String> =
        WeChatContactExt.getCommonGroupNames(wxid)

    fun getCommonGroupCount(wxid: String): Int =
        WeChatContactExt.getCommonGroupCount(wxid)

    fun getFriendsByMessageCount(limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getFriendsByMessageCount(limit)

    fun getSnsLikes(snsId: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsLikes(snsId, limit)

    fun getSnsCommentRows(snsId: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsCommentRows(snsId, limit)

    fun getSnsLikeCount(snsId: Long): Int =
        WeChatSnsExt.getSnsLikeCount(snsId)

    fun getSnsRealCommentCount(snsId: Long): Int =
        WeChatSnsExt.getSnsRealCommentCount(snsId)

    fun getSnsLikeUsers(snsId: Long): List<String> =
        WeChatSnsExt.getSnsLikeUsers(snsId)

    fun getSnsCommentUsers(snsId: Long): List<String> =
        WeChatSnsExt.getSnsCommentUsers(snsId)

    fun getSnsInteractionUsers(snsId: Long): List<String> =
        WeChatSnsExt.getSnsInteractionUsers(snsId)

    fun getSnsCommentsByUser(snsId: Long, userName: String): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsCommentsByUser(snsId, userName)

    fun getSnsLastInteractionTime(snsId: Long): Long =
        WeChatSnsExt.getSnsLastInteractionTime(snsId)

    fun isSnsLikedByMe(snsId: Long): Boolean =
        WeChatSnsExt.isSnsLikedByMe(snsId)

    fun getMyLikedSnsIds(limit: Int): List<Long> =
        WeChatSnsExt.getMyLikedSnsIds(limit)

    fun getMyLikedSnsCount(): Int =
        WeChatSnsExt.getMyLikedSnsCount()

    fun getSnsLikesReceivedCount(): Int =
        WeChatSnsExt.getSnsLikesReceivedCount()

    fun getSnsCommentsReceivedCount(): Int =
        WeChatSnsExt.getSnsCommentsReceivedCount()

    fun getSnsInteractionsReceivedCount(): Int =
        WeChatSnsExt.getSnsInteractionsReceivedCount()

    fun getWhoLikedMe(limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getWhoLikedMe(limit)

    fun getLikesGivenTo(userName: String): Int =
        WeChatSnsExt.getLikesGivenTo(userName)

    fun getSnsUserName(snsId: Long): String =
        WeChatSnsExt.snsUserName(snsId)

    fun getSnsCreateTimeSec(snsId: Long): Long =
        WeChatSnsExt.snsCreateTimeSec(snsId)

    fun getSnsTypeValue(snsId: Long): Int =
        WeChatSnsExt.snsTypeValue(snsId)

    fun getSnsSourceType(snsId: Long): Int =
        WeChatSnsExt.snsSourceType(snsId)

    fun getSnsText(snsId: Long): String =
        WeChatSnsExt.snsText(snsId)

    fun getSnsContentType(snsId: Long): Int =
        WeChatSnsExt.snsContentType(snsId)

    fun getSnsTitle(snsId: Long): String =
        WeChatSnsExt.snsTitle(snsId)

    fun getSnsDescription(snsId: Long): String =
        WeChatSnsExt.snsDescription(snsId)

    fun getSnsMediaCount(snsId: Long): Int =
        WeChatSnsExt.snsMediaCount(snsId)

    fun getSnsMediaUrls(snsId: Long): List<String> =
        WeChatSnsExt.snsMediaUrls(snsId)

    fun getSnsThumbUrls(snsId: Long): List<String> =
        WeChatSnsExt.snsThumbUrls(snsId)

    fun getSnsFirstMediaUrl(snsId: Long): String =
        WeChatSnsExt.snsFirstMediaUrl(snsId)

    fun getSnsVideoUrl(snsId: Long): String =
        WeChatSnsExt.snsVideoUrl(snsId)

    fun getSnsByContentType(contentType: Int, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsByContentType(contentType, limit)

    fun getSnsImagePosts(limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsImagePosts(limit)

    fun getSnsVideoPosts(limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsVideoPosts(limit)

    fun getSnsTextPosts(limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsTextPosts(limit)

    fun getSnsLinkPosts(limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsLinkPosts(limit)

    fun searchSnsByKeyword(keyword: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.searchSnsByKeyword(keyword, limit)

    fun getSnsTotalMediaCount(): Int =
        WeChatSnsExt.getSnsTotalMediaCount()

    fun getSnsTodayCount(): Int =
        WeChatSnsExt.getSnsTodayCount()

    fun getSnsTodayList(limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsTodayList(limit)

    fun getSnsBetween(startSec: Long, endSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsBetween(startSec, endSec, limit)

    fun getSnsBySourceType(sourceType: Int, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getSnsBySourceType(sourceType, limit)

    fun countSnsBySourceType(sourceType: Int): Int =
        WeChatSnsExt.countSnsBySourceType(sourceType)

    fun getMySnsList(limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getMySnsList(limit)

    fun getMySnsCount(): Int =
        WeChatSnsExt.getMySnsCount()

    fun getSnsUserStats(userName: String): Map<String, Any?>? =
        WeChatSnsExt.getSnsUserStats(userName)

    fun getSnsFirstTimeByUser(userName: String): Long =
        WeChatSnsExt.getSnsFirstTimeByUser(userName)

    fun getSnsLastTimeByUser(userName: String): Long =
        WeChatSnsExt.getSnsLastTimeByUser(userName)

    fun getCachedSnsDeletedCount(): Int =
        WeChatSnsExt.getCachedSnsDeletedCount()

    fun getCachedSnsByUser(userName: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getCachedSnsByUser(userName, limit)

    fun getCachedDeletedSnsByUser(userName: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getCachedDeletedSnsByUser(userName, limit)

    fun getCachedSnsCountByUser(userName: String): Int =
        WeChatSnsExt.getCachedSnsCountByUser(userName)

    fun getCachedSnsAuthors(limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.getCachedSnsAuthors(limit)

    fun searchCachedSns(keyword: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsExt.searchCachedSns(keyword, limit)

    fun getCachedSnsMediaTotal(): Int =
        WeChatSnsExt.getCachedSnsMediaTotal()

    fun isSnsCached(snsId: Long): Boolean =
        WeChatSnsExt.isSnsCached(snsId)

    fun isSnsMarkedDeleted(snsId: Long): Boolean =
        WeChatSnsExt.isSnsMarkedDeleted(snsId)

    fun getCachedSnsText(snsId: Long): String =
        WeChatSnsExt.getCachedSnsText(snsId)

    fun getCachedSnsMediaList(snsId: Long): List<Map<String, Any?>> =
        WeChatSnsExt.getCachedSnsMediaList(snsId)

    fun getDeletedSnsCommentCount(snsId: Long): Int =
        WeChatSnsExt.getDeletedSnsCommentCount(snsId)

    fun getConversationDigest(talker: String): String =
        WeChatConversationExt.conversationDigest(talker)

    fun getConversationDigestUser(talker: String): String =
        WeChatConversationExt.conversationDigestUser(talker)

    fun getConversationContent(talker: String): String =
        WeChatConversationExt.conversationContent(talker)

    fun getConversationMsgType(talker: String): String =
        WeChatConversationExt.conversationMsgType(talker)

    fun getConversationFlag(talker: String): Long =
        WeChatConversationExt.conversationFlag(talker)

    fun getConversationParentRef(talker: String): String =
        WeChatConversationExt.conversationParentRef(talker)

    fun getConversationMsgCount(talker: String): Int =
        WeChatConversationExt.conversationMsgCount(talker)

    fun getConversationIsSend(talker: String): Boolean =
        WeChatConversationExt.conversationIsSend(talker)

    fun getConversationField(talker: String, field: String): Any? =
        WeChatConversationExt.conversationField(talker, field)

    fun getTotalConversationMsgCount(): Int =
        WeChatConversationExt.totalConversationMsgCount()

    fun countGroupConversations(): Int =
        WeChatConversationExt.countGroupConversations()

    fun countPrivateConversations(): Int =
        WeChatConversationExt.countPrivateConversations()

    fun countOfficialConversations(): Int =
        WeChatConversationExt.countOfficialConversations()

    fun countTopConversations(): Int =
        WeChatConversationExt.countTopConversations()

    fun countDndConversations(): Int =
        WeChatConversationExt.countDndConversations()

    fun countAtMeConversations(): Int =
        WeChatConversationExt.countAtMeConversations()

    fun dp2px(v: Any?, dp: Double): Int =
        WeChatUiTools.dp2px(v, dp)

    fun px2dp(v: Any?, px: Int): Double =
        WeChatUiTools.px2dp(v, px)

    fun sp2px(v: Any?, sp: Double): Int =
        WeChatUiTools.sp2px(v, sp)

    fun px2sp(v: Any?, px: Int): Double =
        WeChatUiTools.px2sp(v, px)

    fun dp2pxGlobal(dp: Double): Int =
        WeChatUiTools.dp2pxGlobal(dp)

    fun px2dpGlobal(px: Int): Double =
        WeChatUiTools.px2dpGlobal(px)

    fun findViewByIdIn(root: Any?, id: Int): android.view.View? =
        WeChatUiTools.findViewByIdIn(root, id)

    fun findViewByClass(root: Any?, className: String): android.view.View? =
        WeChatUiTools.findViewByClass(root, className)

    fun findViewsByClass(root: Any?, className: String, limit: Int): List<Any?> =
        WeChatUiTools.findViewsByClass(root, className, limit)

    fun findViewByText(root: Any?, text: String): android.view.View? =
        WeChatUiTools.findViewByText(root, text)

    fun findViewByExactText(root: Any?, text: String): android.view.View? =
        WeChatUiTools.findViewByExactText(root, text)

    fun findParentByClass(v: Any?, className: String): android.view.View? =
        WeChatUiTools.findParentByClass(v, className)

    fun getViewClassName(v: Any?): String =
        WeChatUiTools.getViewClassName(v)

    fun getViewSimpleClassName(v: Any?): String =
        WeChatUiTools.getViewSimpleClassName(v)

    fun getViewId(v: Any?): Int =
        WeChatUiTools.getViewId(v)

    fun getViewIdName(v: Any?): String =
        WeChatUiTools.getViewIdName(v)

    fun setViewIdValue(v: Any?, id: Int): Boolean =
        WeChatUiTools.setViewIdValue(v, id)

    fun getViewVisibility(v: Any?): Int =
        WeChatUiTools.getViewVisibility(v)

    fun getViewVisibilityName(v: Any?): String =
        WeChatUiTools.getViewVisibilityName(v)

    fun setViewVisibility(v: Any?, visibility: Int): Boolean =
        WeChatUiTools.setViewVisibility(v, visibility)

    fun setViewVisibilityByName(v: Any?, name: String): Boolean =
        WeChatUiTools.setViewVisibilityByName(v, name)

    fun showView(v: Any?): Boolean =
        WeChatUiTools.showView(v)

    fun hideView(v: Any?): Boolean =
        WeChatUiTools.hideView(v)

    fun goneView(v: Any?): Boolean =
        WeChatUiTools.goneView(v)

    fun isViewVisible(v: Any?): Boolean =
        WeChatUiTools.isViewVisible(v)

    fun isViewShown(v: Any?): Boolean =
        WeChatUiTools.isViewShown(v)

    fun isViewGone(v: Any?): Boolean =
        WeChatUiTools.isViewGone(v)

    fun getViewWidth(v: Any?): Int =
        WeChatUiTools.getViewWidth(v)

    fun getViewHeight(v: Any?): Int =
        WeChatUiTools.getViewHeight(v)

    fun getViewMeasuredWidth(v: Any?): Int =
        WeChatUiTools.getViewMeasuredWidth(v)

    fun getViewMeasuredHeight(v: Any?): Int =
        WeChatUiTools.getViewMeasuredHeight(v)

    fun measureViewWidth(v: Any?): Int =
        WeChatUiTools.measureViewWidth(v)

    fun measureViewHeight(v: Any?): Int =
        WeChatUiTools.measureViewHeight(v)

    fun getViewLeft(v: Any?): Int =
        WeChatUiTools.getViewLeft(v)

    fun getViewTop(v: Any?): Int =
        WeChatUiTools.getViewTop(v)

    fun getViewScreenX(v: Any?): Int =
        WeChatUiTools.getViewScreenX(v)

    fun getViewScreenY(v: Any?): Int =
        WeChatUiTools.getViewScreenY(v)

    fun getViewCenterScreenX(v: Any?): Int =
        WeChatUiTools.getViewCenterScreenX(v)

    fun getViewCenterScreenY(v: Any?): Int =
        WeChatUiTools.getViewCenterScreenY(v)

    fun isViewOnScreen(v: Any?): Boolean =
        WeChatUiTools.isViewOnScreen(v)

    fun getViewAlphaValue(v: Any?): Float =
        WeChatUiTools.getViewAlphaValue(v)

    fun setViewAlphaValue(v: Any?, alpha: Double): Boolean =
        WeChatUiTools.setViewAlphaValue(v, alpha)

    fun setViewEnabledState(v: Any?, enabled: Boolean): Boolean =
        WeChatUiTools.setViewEnabledState(v, enabled)

    fun isViewEnabledState(v: Any?): Boolean =
        WeChatUiTools.isViewEnabledState(v)

    fun setViewClickableState(v: Any?, clickable: Boolean): Boolean =
        WeChatUiTools.setViewClickableState(v, clickable)

    fun setViewSelectedState(v: Any?, selected: Boolean): Boolean =
        WeChatUiTools.setViewSelectedState(v, selected)

    fun isViewSelectedState(v: Any?): Boolean =
        WeChatUiTools.isViewSelectedState(v)

    fun setViewFocusableState(v: Any?, focusable: Boolean): Boolean =
        WeChatUiTools.setViewFocusableState(v, focusable)

    fun requestViewFocus(v: Any?): Boolean =
        WeChatUiTools.requestViewFocus(v)

    fun clearViewFocus(v: Any?): Boolean =
        WeChatUiTools.clearViewFocus(v)

    fun isViewFocused(v: Any?): Boolean =
        WeChatUiTools.isViewFocused(v)

    fun performViewClick(v: Any?): Boolean =
        WeChatUiTools.performViewClick(v)

    fun performViewLongClick(v: Any?): Boolean =
        WeChatUiTools.performViewLongClick(v)

    fun bringViewToFront(v: Any?): Boolean =
        WeChatUiTools.bringViewToFront(v)

    fun getViewTagValue(v: Any?): Any? =
        WeChatUiTools.getViewTagValue(v)

    fun setViewTagValue(v: Any?, tag: Any?): Boolean =
        WeChatUiTools.setViewTagValue(v, tag)

    fun getViewContentDescription(v: Any?): String =
        WeChatUiTools.getViewContentDescription(v)

    fun setViewContentDescription(v: Any?, desc: String): Boolean =
        WeChatUiTools.setViewContentDescription(v, desc)

    fun setViewElevationPx(v: Any?, elevation: Double): Boolean =
        WeChatUiTools.setViewElevationPx(v, elevation)

    fun getViewRotationValue(v: Any?): Float =
        WeChatUiTools.getViewRotationValue(v)

    fun setViewRotationValue(v: Any?, degrees: Double): Boolean =
        WeChatUiTools.setViewRotationValue(v, degrees)

    fun setViewScale(v: Any?, scaleX: Double, scaleY: Double): Boolean =
        WeChatUiTools.setViewScale(v, scaleX, scaleY)

    fun setViewTranslation(v: Any?, xPx: Double, yPx: Double): Boolean =
        WeChatUiTools.setViewTranslation(v, xPx, yPx)

    fun invalidateView(v: Any?): Boolean =
        WeChatUiTools.invalidateView(v)

    fun getViewLayoutWidth(v: Any?): Int =
        WeChatUiTools.getViewLayoutWidth(v)

    fun getViewLayoutHeight(v: Any?): Int =
        WeChatUiTools.getViewLayoutHeight(v)

    fun setViewLayoutSize(v: Any?, widthPx: Int, heightPx: Int): Boolean =
        WeChatUiTools.setViewLayoutSize(v, widthPx, heightPx)

    fun setViewLayoutSizeDp(v: Any?, widthDp: Double, heightDp: Double): Boolean =
        WeChatUiTools.setViewLayoutSizeDp(v, widthDp, heightDp)

    fun getViewMargins(v: Any?): List<Int> =
        WeChatUiTools.getViewMargins(v)

    fun setViewMargins(v: Any?, left: Int, top: Int, right: Int, bottom: Int): Boolean =
        WeChatUiTools.setViewMargins(v, left, top, right, bottom)

    fun setViewMarginsDp(v: Any?, left: Double, top: Double, right: Double, bottom: Double): Boolean =
        WeChatUiTools.setViewMarginsDp(v, left, top, right, bottom)

    fun setViewPaddingPx(v: Any?, left: Int, top: Int, right: Int, bottom: Int): Boolean =
        WeChatUiTools.setViewPaddingPx(v, left, top, right, bottom)

    fun setViewPaddingDp(v: Any?, left: Double, top: Double, right: Double, bottom: Double): Boolean =
        WeChatUiTools.setViewPaddingDp(v, left, top, right, bottom)

    fun getViewPadding(v: Any?): List<Int> =
        WeChatUiTools.getViewPadding(v)

    fun getViewWeight(v: Any?): Float =
        WeChatUiTools.getViewWeight(v)

    fun setViewWeight(v: Any?, weight: Double): Boolean =
        WeChatUiTools.setViewWeight(v, weight)

    fun setViewMinSize(v: Any?, widthPx: Int, heightPx: Int): Boolean =
        WeChatUiTools.setViewMinSize(v, widthPx, heightPx)

    fun getChildCountOf(v: Any?): Int =
        WeChatUiTools.getChildCountOf(v)

    fun getChildViewAt(v: Any?, index: Int): android.view.View? =
        WeChatUiTools.getChildViewAt(v, index)

    fun getParentView(v: Any?): android.view.View? =
        WeChatUiTools.getParentView(v)

    fun addChildView(parent: Any?, child: Any?): Boolean =
        WeChatUiTools.addChildView(parent, child)

    fun removeChildView(parent: Any?, child: Any?): Boolean =
        WeChatUiTools.removeChildView(parent, child)

    fun removeViewFromParent(v: Any?): Boolean =
        WeChatUiTools.removeViewFromParent(v)

    fun removeAllChildViews(v: Any?): Boolean =
        WeChatUiTools.removeAllChildViews(v)

    fun getChildIndex(parent: Any?, child: Any?): Int =
        WeChatUiTools.getChildIndex(parent, child)

    fun countViewsInTree(root: Any?): Int =
        WeChatUiTools.countViewsInTree(root)

    fun getViewText(v: Any?): String =
        WeChatUiTools.getViewText(v)

    fun setViewText(v: Any?, text: String): Boolean =
        WeChatUiTools.setViewText(v, text)

    fun appendViewText(v: Any?, text: String): Boolean =
        WeChatUiTools.appendViewText(v, text)

    fun getViewTextLength(v: Any?): Int =
        WeChatUiTools.getViewTextLength(v)

    fun getViewHintText(v: Any?): String =
        WeChatUiTools.getViewHintText(v)

    fun setViewHintText(v: Any?, hint: String): Boolean =
        WeChatUiTools.setViewHintText(v, hint)

    fun getTextSizePx(v: Any?): Float =
        WeChatUiTools.getTextSizePx(v)

    fun setTextSizeSp(v: Any?, sp: Double): Boolean =
        WeChatUiTools.setTextSizeSp(v, sp)

    fun setTextSizePx(v: Any?, px: Double): Boolean =
        WeChatUiTools.setTextSizePx(v, px)

    fun setTextColorValue(v: Any?, color: Int): Boolean =
        WeChatUiTools.setTextColorValue(v, color)

    fun setTextColorHex(v: Any?, hex: String): Boolean =
        WeChatUiTools.setTextColorHex(v, hex)

    fun getTextColorValue(v: Any?): Int =
        WeChatUiTools.getTextColorValue(v)

    fun setTextBold(v: Any?, bold: Boolean): Boolean =
        WeChatUiTools.setTextBold(v, bold)

    fun setTextItalic(v: Any?, italic: Boolean): Boolean =
        WeChatUiTools.setTextItalic(v, italic)

    fun setTextStyleValue(v: Any?, style: Int): Boolean =
        WeChatUiTools.setTextStyleValue(v, style)

    fun setTextGravityValue(v: Any?, gravity: Int): Boolean =
        WeChatUiTools.setTextGravityValue(v, gravity)

    fun getTextGravityValue(v: Any?): Int =
        WeChatUiTools.getTextGravityValue(v)

    fun setTextMaxLines(v: Any?, maxLines: Int): Boolean =
        WeChatUiTools.setTextMaxLines(v, maxLines)

    fun getTextMaxLines(v: Any?): Int =
        WeChatUiTools.getTextMaxLines(v)

    fun setTextMinLines(v: Any?, minLines: Int): Boolean =
        WeChatUiTools.setTextMinLines(v, minLines)

    fun setTextSingleLine(v: Any?, singleLine: Boolean): Boolean =
        WeChatUiTools.setTextSingleLine(v, singleLine)

    fun setTextAllCaps(v: Any?, allCaps: Boolean): Boolean =
        WeChatUiTools.setTextAllCaps(v, allCaps)

    fun getTextLineCount(v: Any?): Int =
        WeChatUiTools.getTextLineCount(v)

    fun setTextLetterSpacing(v: Any?, spacing: Double): Boolean =
        WeChatUiTools.setTextLetterSpacing(v, spacing)

    fun getTextLetterSpacing(v: Any?): Float =
        WeChatUiTools.getTextLetterSpacing(v)

    fun setTextLineSpacing(v: Any?, addPx: Double, mult: Double): Boolean =
        WeChatUiTools.setTextLineSpacing(v, addPx, mult)

    fun setTextUnderline(v: Any?, underline: Boolean): Boolean =
        WeChatUiTools.setTextUnderline(v, underline)

    fun setTextStrikeThrough(v: Any?, strike: Boolean): Boolean =
        WeChatUiTools.setTextStrikeThrough(v, strike)

    fun setEditSelection(v: Any?, start: Int, end: Int): Boolean =
        WeChatUiTools.setEditSelection(v, start, end)

    fun getEditSelectionStart(v: Any?): Int =
        WeChatUiTools.getEditSelectionStart(v)

    fun getEditSelectionEnd(v: Any?): Int =
        WeChatUiTools.getEditSelectionEnd(v)

    fun selectAllEditText(v: Any?): Boolean =
        WeChatUiTools.selectAllEditText(v)

    fun setEditInputType(v: Any?, inputType: Int): Boolean =
        WeChatUiTools.setEditInputType(v, inputType)

    fun getEditInputType(v: Any?): Int =
        WeChatUiTools.getEditInputType(v)

    fun setImageFromFile(v: Any?, path: String): Boolean =
        WeChatUiTools.setImageFromFile(v, path)

    fun setImageScaleType(v: Any?, typeName: String): Boolean =
        WeChatUiTools.setImageScaleType(v, typeName)

    fun getImageScaleType(v: Any?): String =
        WeChatUiTools.getImageScaleType(v)

    fun setImageTintColor(v: Any?, color: Int): Boolean =
        WeChatUiTools.setImageTintColor(v, color)

    fun clearImageTint(v: Any?): Boolean =
        WeChatUiTools.clearImageTint(v)

    fun getImageIntrinsicSize(v: Any?): List<Int> =
        WeChatUiTools.getImageIntrinsicSize(v)

    fun setViewBackgroundColorValue(v: Any?, color: Int): Boolean =
        WeChatUiTools.setViewBackgroundColorValue(v, color)

    fun setViewBackgroundHex(v: Any?, hex: String): Boolean =
        WeChatUiTools.setViewBackgroundHex(v, hex)

    fun setViewCornerBackground(v: Any?, color: Int, radiusDp: Double): Boolean =
        WeChatUiTools.setViewCornerBackground(v, color, radiusDp)

    fun setViewStrokeBackground(v: Any?, bgColor: Int, radiusDp: Double, strokeWidthDp: Double, strokeColor: Int): Boolean =
        WeChatUiTools.setViewStrokeBackground(v, bgColor, radiusDp, strokeWidthDp, strokeColor)

    fun setViewGradientBackground(v: Any?, startColor: Int, endColor: Int, radiusDp: Double): Boolean =
        WeChatUiTools.setViewGradientBackground(v, startColor, endColor, radiusDp)

    fun setViewCircleBackground(v: Any?, color: Int): Boolean =
        WeChatUiTools.setViewCircleBackground(v, color)

    fun clearViewBackground(v: Any?): Boolean =
        WeChatUiTools.clearViewBackground(v)

    fun animateViewAlpha(v: Any?, toAlpha: Double, durationMs: Long): Boolean =
        WeChatUiTools.animateViewAlpha(v, toAlpha, durationMs)

    fun animateViewTranslation(v: Any?, toX: Double, toY: Double, durationMs: Long): Boolean =
        WeChatUiTools.animateViewTranslation(v, toX, toY, durationMs)

    fun animateViewScale(v: Any?, toScaleX: Double, toScaleY: Double, durationMs: Long): Boolean =
        WeChatUiTools.animateViewScale(v, toScaleX, toScaleY, durationMs)

    fun animateViewRotation(v: Any?, toDegrees: Double, durationMs: Long): Boolean =
        WeChatUiTools.animateViewRotation(v, toDegrees, durationMs)

    fun cancelViewAnimation(v: Any?): Boolean =
        WeChatUiTools.cancelViewAnimation(v)

    fun getViewScrollX(v: Any?): Int =
        WeChatUiTools.getViewScrollX(v)

    fun getViewScrollY(v: Any?): Int =
        WeChatUiTools.getViewScrollY(v)

    fun scrollViewTo(v: Any?, x: Int, y: Int): Boolean =
        WeChatUiTools.scrollViewTo(v, x, y)

    fun smoothScrollViewTo(v: Any?, x: Int, y: Int): Boolean =
        WeChatUiTools.smoothScrollViewTo(v, x, y)

    fun scrollViewToTop(v: Any?): Boolean =
        WeChatUiTools.scrollViewToTop(v)

    fun scrollViewToBottom(v: Any?): Boolean =
        WeChatUiTools.scrollViewToBottom(v)

    fun isViewChecked(v: Any?): Boolean =
        WeChatUiTools.isViewChecked(v)

    fun setViewChecked(v: Any?, checked: Boolean): Boolean =
        WeChatUiTools.setViewChecked(v, checked)

    fun getViewProgress(v: Any?): Int =
        WeChatUiTools.getViewProgress(v)

    fun setViewProgress(v: Any?, progress: Int): Boolean =
        WeChatUiTools.setViewProgress(v, progress)

    fun getViewMaxProgress(v: Any?): Int =
        WeChatUiTools.getViewMaxProgress(v)

    fun viewToImageFile(v: Any?, path: String): Boolean =
        WeChatUiTools.viewToImageFile(v, path)

    fun activityToImageFile(activity: Any?, path: String): Boolean =
        WeChatUiTools.activityToImageFile(activity, path)

    fun getStatusBarHeightPx(v: Any?): Int =
        WeChatUiTools.getStatusBarHeightPx(v)

    fun getNavigationBarHeightPx(v: Any?): Int =
        WeChatUiTools.getNavigationBarHeightPx(v)

    fun getScreenWidthDp(v: Any?): Int =
        WeChatUiTools.getScreenWidthDp(v)

    fun getScreenHeightDp(v: Any?): Int =
        WeChatUiTools.getScreenHeightDp(v)

    fun getScreenOrientationName(v: Any?): String =
        WeChatUiTools.getScreenOrientationName(v)

    fun getWindowBrightnessValue(activity: Any?): Float =
        WeChatUiTools.getWindowBrightnessValue(activity)

    fun setWindowBrightnessValue(activity: Any?, brightness: Double): Boolean =
        WeChatUiTools.setWindowBrightnessValue(activity, brightness)

    fun setKeepScreenOn(activity: Any?, on: Boolean): Boolean =
        WeChatUiTools.setKeepScreenOn(activity, on)

    fun setStatusBarColorValue(activity: Any?, color: Int): Boolean =
        WeChatUiTools.setStatusBarColorValue(activity, color)

    fun setNavigationBarColorValue(activity: Any?, color: Int): Boolean =
        WeChatUiTools.setNavigationBarColorValue(activity, color)

    fun setActivityTitleText(activity: Any?, title: String): Boolean =
        WeChatUiTools.setActivityTitleText(activity, title)

    fun finishActivity(activity: Any?): Boolean =
        WeChatUiTools.finishActivity(activity)

    fun isKeyboardVisible(activity: Any?): Boolean =
        WeChatUiTools.isKeyboardVisible(activity)

    fun getFocusedView(activity: Any?): android.view.View? =
        WeChatUiTools.getFocusedView(activity)

    fun getFocusedViewText(activity: Any?): String =
        WeChatUiTools.getFocusedViewText(activity)

    fun getFocusedViewClassName(activity: Any?): String =
        WeChatUiTools.getFocusedViewClassName(activity)

    fun getRealScreenSize(): List<Int> =
        WeChatUiTools.getRealScreenSize()

    fun getScreenRefreshRate(): Float =
        WeChatUiTools.getScreenRefreshRate()

    fun getBuildBrand(): String =
        WeChatDeviceInfo.buildBrand()

    fun getBuildManufacturer(): String =
        WeChatDeviceInfo.buildManufacturer()

    fun getBuildProduct(): String =
        WeChatDeviceInfo.buildProduct()

    fun getBuildDevice(): String =
        WeChatDeviceInfo.buildDevice()

    fun getBuildDisplay(): String =
        WeChatDeviceInfo.buildDisplay()

    fun getBuildId(): String =
        WeChatDeviceInfo.buildId()

    fun getBuildTime(): Long =
        WeChatDeviceInfo.buildTime()

    fun getAndroidRelease(): String =
        WeChatDeviceInfo.androidRelease()

    fun getAndroidSdkInt(): Int =
        WeChatDeviceInfo.androidSdkInt()

    fun getAndroidCodename(): String =
        WeChatDeviceInfo.androidCodename()

    fun getAndroidSecurityPatch(): String =
        WeChatDeviceInfo.androidSecurityPatch()

    fun getDeviceName(): String =
        WeChatDeviceInfo.deviceName()

    fun getScreenInches(): Double =
        WeChatDeviceInfo.screenInches()

    fun getScreenResolutionText(): String =
        WeChatDeviceInfo.screenResolutionText()

    fun getScreenAspectRatio(): String =
        WeChatDeviceInfo.screenAspectRatio()

    fun getBatteryStatusText(): String =
        WeChatDeviceInfo.batteryStatusText()

    fun getBatteryHealthText(): String =
        WeChatDeviceInfo.batteryHealthText()

    fun getBatteryPluggedText(): String =
        WeChatDeviceInfo.batteryPluggedText()

    fun isBatteryPresent(): Boolean =
        WeChatDeviceInfo.isBatteryPresent()

    fun getBatteryTechnology(): String =
        WeChatDeviceInfo.batteryTechnology()

    fun isWifiConnected(): Boolean =
        WeChatDeviceInfo.isWifiConnected()

    fun isMobileConnected(): Boolean =
        WeChatDeviceInfo.isMobileConnected()

    fun isVpnActive(): Boolean =
        WeChatDeviceInfo.isVpnActive()

    fun isEthernetConnected(): Boolean =
        WeChatDeviceInfo.isEthernetConnected()

    fun hasInternet(): Boolean =
        WeChatDeviceInfo.hasInternet()

    fun isNetworkMetered(): Boolean =
        WeChatDeviceInfo.isNetworkMetered()

    fun isNetworkRoaming(): Boolean =
        WeChatDeviceInfo.isNetworkRoaming()

    fun getActiveNetworkTypeName(): String =
        WeChatDeviceInfo.activeNetworkTypeName()

    fun getDownstreamBandwidthKbps(): Int =
        WeChatDeviceInfo.downstreamBandwidthKbps()

    fun getUpstreamBandwidthKbps(): Int =
        WeChatDeviceInfo.upstreamBandwidthKbps()

    fun getWeChatInstallTime(): Long =
        WeChatDeviceInfo.wechatInstallTime()

    fun getWeChatUpdateTime(): Long =
        WeChatDeviceInfo.wechatUpdateTime()

    fun getAppInstallTime(packageName: String): Long =
        WeChatDeviceInfo.appInstallTime(packageName)

    fun getAppUpdateTime(packageName: String): Long =
        WeChatDeviceInfo.appUpdateTime(packageName)

    fun getAppVersionNameOf(packageName: String): String =
        WeChatDeviceInfo.appVersionNameOf(packageName)

    fun getAppVersionCodeOf(packageName: String): Long =
        WeChatDeviceInfo.appVersionCodeOf(packageName)

    fun getAppLabelOf(packageName: String): String =
        WeChatDeviceInfo.appLabelOf(packageName)

    fun isSystemApp(packageName: String): Boolean =
        WeChatDeviceInfo.isSystemApp(packageName)

    fun getInstalledAppCount(): Int =
        WeChatDeviceInfo.installedAppCount()

    fun getHostPackageName(): String =
        WeChatDeviceInfo.hostPackageName()

    fun getHostTargetSdk(): Int =
        WeChatDeviceInfo.hostTargetSdk()

    fun getHostAppName(): String =
        WeChatDeviceInfo.hostAppName()

    fun getHostDataDirPath(): String =
        WeChatDeviceInfo.hostDataDirPath()

    fun getHostFilesDirPath(): String =
        WeChatDeviceInfo.hostFilesDirPath()

    fun getHostCacheDirPath(): String =
        WeChatDeviceInfo.hostCacheDirPath()

    fun getHostExternalFilesPath(): String =
        WeChatDeviceInfo.hostExternalFilesPath()

    fun getSdcardPath(): String =
        WeChatDeviceInfo.sdcardPath()

    fun isSdcardMounted(): Boolean =
        WeChatDeviceInfo.isSdcardMounted()

    fun getDiskFreeForPath(path: String): Long =
        WeChatDeviceInfo.diskFreeForPath(path)

    fun getDiskTotalForPath(path: String): Long =
        WeChatDeviceInfo.diskTotalForPath(path)

    fun getSystemCountry(): String =
        WeChatDeviceInfo.systemCountry()

    fun getSystemLocaleTag(): String =
        WeChatDeviceInfo.systemLocaleTag()

    fun is24HourFormat(): Boolean =
        WeChatDeviceInfo.is24HourFormat()

    fun getBootTimeMillis(): Long =
        WeChatDeviceInfo.bootTimeMillis()

    fun getCurrentTimeSeconds(): Long =
        WeChatDeviceInfo.currentTimeSeconds()

    fun getTimeZoneOffsetHours(): Double =
        WeChatDeviceInfo.timeZoneOffsetHours()

    fun strLength(s: String): Int =
        WeChatToolExt2.strLength(s)

    fun strIsEmpty(s: String): Boolean =
        WeChatToolExt2.strIsEmpty(s)

    fun strIsBlank(s: String): Boolean =
        WeChatToolExt2.strIsBlank(s)

    fun strTrim(s: String): String =
        WeChatToolExt2.strTrim(s)

    fun strUpper(s: String): String =
        WeChatToolExt2.strUpper(s)

    fun strLower(s: String): String =
        WeChatToolExt2.strLower(s)

    fun strCapitalize(s: String): String =
        WeChatToolExt2.strCapitalize(s)

    fun strReverse(s: String): String =
        WeChatToolExt2.strReverse(s)

    fun strRepeat(s: String, count: Int): String =
        WeChatToolExt2.strRepeat(s, count)

    fun strReplace(s: String, old: String, newVal: String): String =
        WeChatToolExt2.strReplace(s, old, newVal)

    fun strReplaceRegex(s: String, regex: String, newVal: String): String =
        WeChatToolExt2.strReplaceRegex(s, regex, newVal)

    fun strContains(s: String, sub: String): Boolean =
        WeChatToolExt2.strContains(s, sub)

    fun strContainsIgnoreCase(s: String, sub: String): Boolean =
        WeChatToolExt2.strContainsIgnoreCase(s, sub)

    fun strStartsWith(s: String, prefix: String): Boolean =
        WeChatToolExt2.strStartsWith(s, prefix)

    fun strEndsWith(s: String, suffix: String): Boolean =
        WeChatToolExt2.strEndsWith(s, suffix)

    fun strIndexOf(s: String, sub: String): Int =
        WeChatToolExt2.strIndexOf(s, sub)

    fun strLastIndexOf(s: String, sub: String): Int =
        WeChatToolExt2.strLastIndexOf(s, sub)

    fun strSubstring(s: String, start: Int, end: Int): String =
        WeChatToolExt2.strSubstring(s, start, end)

    fun strSubstringAfter(s: String, sep: String): String =
        WeChatToolExt2.strSubstringAfter(s, sep)

    fun strSubstringBefore(s: String, sep: String): String =
        WeChatToolExt2.strSubstringBefore(s, sep)

    fun strSubstringAfterLast(s: String, sep: String): String =
        WeChatToolExt2.strSubstringAfterLast(s, sep)

    fun strSubstringBeforeLast(s: String, sep: String): String =
        WeChatToolExt2.strSubstringBeforeLast(s, sep)

    fun strSplit(s: String, sep: String): List<String> =
        WeChatToolExt2.strSplit(s, sep)

    fun strSplitLines(s: String): List<String> =
        WeChatToolExt2.strSplitLines(s)

    fun strJoin(list: List<Any?>, sep: String): String =
        WeChatToolExt2.strJoin(list, sep)

    fun strPadStart(s: String, length: Int, pad: String): String =
        WeChatToolExt2.strPadStart(s, length, pad)

    fun strPadEnd(s: String, length: Int, pad: String): String =
        WeChatToolExt2.strPadEnd(s, length, pad)

    fun strCountMatches(s: String, sub: String): Int =
        WeChatToolExt2.strCountMatches(s, sub)

    fun strRemovePrefix(s: String, prefix: String): String =
        WeChatToolExt2.strRemovePrefix(s, prefix)

    fun strRemoveSuffix(s: String, suffix: String): String =
        WeChatToolExt2.strRemoveSuffix(s, suffix)

    fun strMatchesRegex(s: String, regex: String): Boolean =
        WeChatToolExt2.strMatchesRegex(s, regex)

    fun strFindFirst(s: String, regex: String): String =
        WeChatToolExt2.strFindFirst(s, regex)

    fun strFindAll(s: String, regex: String): List<String> =
        WeChatToolExt2.strFindAll(s, regex)

    fun strFindAllGroups(s: String, regex: String): List<String> =
        WeChatToolExt2.strFindAllGroups(s, regex)

    fun strTruncate(s: String, maxLen: Int, ellipsis: String): String =
        WeChatToolExt2.strTruncate(s, maxLen, ellipsis)

    fun strMiddleEllipsis(s: String, maxLen: Int): String =
        WeChatToolExt2.strMiddleEllipsis(s, maxLen)

    fun strWordCount(s: String): Int =
        WeChatToolExt2.strWordCount(s)

    fun strLineCount(s: String): Int =
        WeChatToolExt2.strLineCount(s)

    fun strByteLength(s: String): Int =
        WeChatToolExt2.strByteLength(s)

    fun strCharAt(s: String, index: Int): String =
        WeChatToolExt2.strCharAt(s, index)

    fun strFirstChars(s: String, n: Int): String =
        WeChatToolExt2.strFirstChars(s, n)

    fun strLastChars(s: String, n: Int): String =
        WeChatToolExt2.strLastChars(s, n)

    fun strKeepDigits(s: String): String =
        WeChatToolExt2.strKeepDigits(s)

    fun strKeepLetters(s: String): String =
        WeChatToolExt2.strKeepLetters(s)

    fun strRemoveAllRegex(s: String, regex: String): String =
        WeChatToolExt2.strRemoveAllRegex(s, regex)

    fun strIsNumeric(s: String): Boolean =
        WeChatToolExt2.strIsNumeric(s)

    fun strIsDigits(s: String): Boolean =
        WeChatToolExt2.strIsDigits(s)

    fun strIsLetters(s: String): Boolean =
        WeChatToolExt2.strIsLetters(s)

    fun strContainsChinese(s: String): Boolean =
        WeChatToolExt2.strContainsChinese(s)

    fun strCountChinese(s: String): Int =
        WeChatToolExt2.strCountChinese(s)

    fun strIsEmail(s: String): Boolean =
        WeChatToolExt2.strIsEmail(s)

    fun strIsPhoneCn(s: String): Boolean =
        WeChatToolExt2.strIsPhoneCn(s)

    fun strIsUrl(s: String): Boolean =
        WeChatToolExt2.strIsUrl(s)

    fun strMaskMiddle(s: String, head: Int, tail: Int): String =
        WeChatToolExt2.strMaskMiddle(s, head, tail)

    fun strCamelToSnake(s: String): String =
        WeChatToolExt2.strCamelToSnake(s)

    fun strSnakeToCamel(s: String): String =
        WeChatToolExt2.strSnakeToCamel(s)

    fun strStripHtml(s: String): String =
        WeChatToolExt2.strStripHtml(s)

    fun strEscapeHtml(s: String): String =
        WeChatToolExt2.strEscapeHtml(s)

    fun strUnescapeHtml(s: String): String =
        WeChatToolExt2.strUnescapeHtml(s)

    fun strToIntList(s: String, sep: String): List<Int> =
        WeChatToolExt2.strToIntList(s, sep)

    fun strDomainOfUrl(url: String): String =
        WeChatToolExt2.strDomainOfUrl(url)

    fun strFileNameOfUrl(url: String): String =
        WeChatToolExt2.strFileNameOfUrl(url)

    fun strLevenshtein(a: String, b: String): Int =
        WeChatToolExt2.strLevenshtein(a, b)

    fun strSimilarity(a: String, b: String): Double =
        WeChatToolExt2.strSimilarity(a, b)

    fun strFormat(format: String, args: List<Any?>): String =
        WeChatToolExt2.strFormat(format, args)

    fun numClampInt(value: Int, min: Int, max: Int): Int =
        WeChatToolExt2.numClampInt(value, min, max)

    fun numClampLong(value: Long, min: Long, max: Long): Long =
        WeChatToolExt2.numClampLong(value, min, max)

    fun numClampDouble(value: Double, min: Double, max: Double): Double =
        WeChatToolExt2.numClampDouble(value, min, max)

    fun numAbsInt(value: Int): Int =
        WeChatToolExt2.numAbsInt(value)

    fun numAbsLong(value: Long): Long =
        WeChatToolExt2.numAbsLong(value)

    fun numAbsDouble(value: Double): Double =
        WeChatToolExt2.numAbsDouble(value)

    fun numMaxInt(a: Int, b: Int): Int =
        WeChatToolExt2.numMaxInt(a, b)

    fun numMinInt(a: Int, b: Int): Int =
        WeChatToolExt2.numMinInt(a, b)

    fun numPow(base: Double, exp: Double): Double =
        WeChatToolExt2.numPow(base, exp)

    fun numSqrt(value: Double): Double =
        WeChatToolExt2.numSqrt(value)

    fun numRound(value: Double, digits: Int): Double =
        WeChatToolExt2.numRound(value, digits)

    fun numFloor(value: Double): Long =
        WeChatToolExt2.numFloor(value)

    fun numCeil(value: Double): Long =
        WeChatToolExt2.numCeil(value)

    fun numPercent(part: Double, total: Double): Double =
        WeChatToolExt2.numPercent(part, total)

    fun numPercentText(part: Double, total: Double, digits: Int): String =
        WeChatToolExt2.numPercentText(part, total, digits)

    fun numFormatDecimal(value: Double, digits: Int): String =
        WeChatToolExt2.numFormatDecimal(value, digits)

    fun numFormatThousands(value: Long): String =
        WeChatToolExt2.numFormatThousands(value)

    fun numFormatMoney(value: Double): String =
        WeChatToolExt2.numFormatMoney(value)

    fun numFormatCountCn(value: Long): String =
        WeChatToolExt2.numFormatCountCn(value)

    fun numFormatBytes(bytes: Long): String =
        WeChatToolExt2.numFormatBytes(bytes)

    fun numFormatDuration(ms: Long): String =
        WeChatToolExt2.numFormatDuration(ms)

    fun numFormatDistance(meters: Double): String =
        WeChatToolExt2.numFormatDistance(meters)

    fun numToHex(value: Long): String =
        WeChatToolExt2.numToHex(value)

    fun numFromHex(hex: String): Long =
        WeChatToolExt2.numFromHex(hex)

    fun numToBinary(value: Long): String =
        WeChatToolExt2.numToBinary(value)

    fun numToOctal(value: Long): String =
        WeChatToolExt2.numToOctal(value)

    fun numRandomInt(min: Int, max: Int): Int =
        WeChatToolExt2.numRandomInt(min, max)

    fun numRandomLong(min: Long, max: Long): Long =
        WeChatToolExt2.numRandomLong(min, max)

    fun numRandomDouble(): Double =
        WeChatToolExt2.numRandomDouble()

    fun numIsPrime(n: Long): Boolean =
        WeChatToolExt2.numIsPrime(n)

    fun numGcd(a: Long, b: Long): Long =
        WeChatToolExt2.numGcd(a, b)

    fun numLcm(a: Long, b: Long): Long =
        WeChatToolExt2.numLcm(a, b)

    fun numFactorial(n: Int): Long =
        WeChatToolExt2.numFactorial(n)

    fun numDigitSum(n: Long): Int =
        WeChatToolExt2.numDigitSum(n)

    fun numIsEven(n: Long): Boolean =
        WeChatToolExt2.numIsEven(n)

    fun numIsOdd(n: Long): Boolean =
        WeChatToolExt2.numIsOdd(n)

    fun numParseInt(s: String, def: Int): Int =
        WeChatToolExt2.numParseInt(s, def)

    fun numParseLong(s: String, def: Long): Long =
        WeChatToolExt2.numParseLong(s, def)

    fun numParseDouble(s: String, def: Double): Double =
        WeChatToolExt2.numParseDouble(s, def)

    fun numSumList(list: List<Any?>): Double =
        WeChatToolExt2.numSumList(list)

    fun numAvgList(list: List<Any?>): Double =
        WeChatToolExt2.numAvgList(list)

    fun numMaxInList(list: List<Any?>): Double =
        WeChatToolExt2.numMaxInList(list)

    fun numMinInList(list: List<Any?>): Double =
        WeChatToolExt2.numMinInList(list)

    fun numMedianInList(list: List<Any?>): Double =
        WeChatToolExt2.numMedianInList(list)

    fun dateNowSeconds(): Long =
        WeChatToolExt2.dateNowSeconds()

    fun dateParse(text: String, pattern: String): Long =
        WeChatToolExt2.dateParse(text, pattern)

    fun dateAddDays(ms: Long, days: Int): Long =
        WeChatToolExt2.dateAddDays(ms, days)

    fun dateAddHours(ms: Long, hours: Int): Long =
        WeChatToolExt2.dateAddHours(ms, hours)

    fun dateAddMinutes(ms: Long, minutes: Int): Long =
        WeChatToolExt2.dateAddMinutes(ms, minutes)

    fun dateAddSeconds(ms: Long, seconds: Int): Long =
        WeChatToolExt2.dateAddSeconds(ms, seconds)

    fun dateAddWeeks(ms: Long, weeks: Int): Long =
        WeChatToolExt2.dateAddWeeks(ms, weeks)

    fun dateAddMonths(ms: Long, months: Int): Long =
        WeChatToolExt2.dateAddMonths(ms, months)

    fun dateAddYears(ms: Long, years: Int): Long =
        WeChatToolExt2.dateAddYears(ms, years)

    fun dateDiffDays(a: Long, b: Long): Long =
        WeChatToolExt2.dateDiffDays(a, b)

    fun dateDiffHours(a: Long, b: Long): Long =
        WeChatToolExt2.dateDiffHours(a, b)

    fun dateDiffMinutes(a: Long, b: Long): Long =
        WeChatToolExt2.dateDiffMinutes(a, b)

    fun dateDiffSeconds(a: Long, b: Long): Long =
        WeChatToolExt2.dateDiffSeconds(a, b)

    fun dateDiffYears(a: Long, b: Long): Int =
        WeChatToolExt2.dateDiffYears(a, b)

    fun dateStartOfDay(ms: Long): Long =
        WeChatToolExt2.dateStartOfDay(ms)

    fun dateEndOfDay(ms: Long): Long =
        WeChatToolExt2.dateEndOfDay(ms)

    fun dateStartOfMonth(ms: Long): Long =
        WeChatToolExt2.dateStartOfMonth(ms)

    fun dateEndOfMonth(ms: Long): Long =
        WeChatToolExt2.dateEndOfMonth(ms)

    fun dateStartOfWeek(ms: Long): Long =
        WeChatToolExt2.dateStartOfWeek(ms)

    fun dateEndOfWeek(ms: Long): Long =
        WeChatToolExt2.dateEndOfWeek(ms)

    fun dateStartOfYear(ms: Long): Long =
        WeChatToolExt2.dateStartOfYear(ms)

    fun dateYearOf(ms: Long): Int =
        WeChatToolExt2.dateYearOf(ms)

    fun dateMonthOf(ms: Long): Int =
        WeChatToolExt2.dateMonthOf(ms)

    fun dateDayOf(ms: Long): Int =
        WeChatToolExt2.dateDayOf(ms)

    fun dateHourOf(ms: Long): Int =
        WeChatToolExt2.dateHourOf(ms)

    fun dateMinuteOf(ms: Long): Int =
        WeChatToolExt2.dateMinuteOf(ms)

    fun dateSecondOf(ms: Long): Int =
        WeChatToolExt2.dateSecondOf(ms)

    fun dateWeekdayOf(ms: Long): Int =
        WeChatToolExt2.dateWeekdayOf(ms)

    fun dateWeekdayTextCn(ms: Long): String =
        WeChatToolExt2.dateWeekdayTextCn(ms)

    fun dateDayOfYearOf(ms: Long): Int =
        WeChatToolExt2.dateDayOfYearOf(ms)

    fun dateWeekOfYearOf(ms: Long): Int =
        WeChatToolExt2.dateWeekOfYearOf(ms)

    fun dateQuarterOf(ms: Long): Int =
        WeChatToolExt2.dateQuarterOf(ms)

    fun dateIsLeapYear(year: Int): Boolean =
        WeChatToolExt2.dateIsLeapYear(year)

    fun dateDaysInMonth(year: Int, month: Int): Int =
        WeChatToolExt2.dateDaysInMonth(year, month)

    fun dateIsToday(ms: Long): Boolean =
        WeChatToolExt2.dateIsToday(ms)

    fun dateIsYesterday(ms: Long): Boolean =
        WeChatToolExt2.dateIsYesterday(ms)

    fun dateIsTomorrow(ms: Long): Boolean =
        WeChatToolExt2.dateIsTomorrow(ms)

    fun dateIsThisWeek(ms: Long): Boolean =
        WeChatToolExt2.dateIsThisWeek(ms)

    fun dateIsThisMonth(ms: Long): Boolean =
        WeChatToolExt2.dateIsThisMonth(ms)

    fun dateIsWeekend(ms: Long): Boolean =
        WeChatToolExt2.dateIsWeekend(ms)

    fun dateIsSameDay(a: Long, b: Long): Boolean =
        WeChatToolExt2.dateIsSameDay(a, b)

    fun dateFromYmd(year: Int, month: Int, day: Int): Long =
        WeChatToolExt2.dateFromYmd(year, month, day)

    fun dateFromYmdHms(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        WeChatToolExt2.dateFromYmdHms(year, month, day, hour, minute, second)

    fun dateAgeYears(birthMs: Long): Int =
        WeChatToolExt2.dateAgeYears(birthMs)

    fun dateTimeAgoText(ms: Long): String =
        WeChatToolExt2.dateTimeAgoText(ms)

    fun dateFormatCn(ms: Long): String =
        WeChatToolExt2.dateFormatCn(ms)

    fun dateTodayText(pattern: String): String =
        WeChatToolExt2.dateTodayText(pattern)

    fun listSizeOf(list: List<Any?>): Int =
        WeChatToolExt2.listSizeOf(list)

    fun listIsEmptyOf(list: List<Any?>): Boolean =
        WeChatToolExt2.listIsEmptyOf(list)

    fun listGetAt(list: List<Any?>, index: Int): Any? =
        WeChatToolExt2.listGetAt(list, index)

    fun listGetStringAt(list: List<Any?>, index: Int, def: String): String =
        WeChatToolExt2.listGetStringAt(list, index, def)

    fun listFirstOf(list: List<Any?>): Any? =
        WeChatToolExt2.listFirstOf(list)

    fun listLastOf(list: List<Any?>): Any? =
        WeChatToolExt2.listLastOf(list)

    fun listContainsValue(list: List<Any?>, value: Any?): Boolean =
        WeChatToolExt2.listContainsValue(list, value)

    fun listIndexOfValue(list: List<Any?>, value: Any?): Int =
        WeChatToolExt2.listIndexOfValue(list, value)

    fun listReversedOf(list: List<Any?>): List<Any?> =
        WeChatToolExt2.listReversedOf(list)

    fun listSortedStrings(list: List<Any?>): List<String> =
        WeChatToolExt2.listSortedStrings(list)

    fun listSortedNumbers(list: List<Any?>): List<Double> =
        WeChatToolExt2.listSortedNumbers(list)

    fun listDistinctValues(list: List<Any?>): List<Any?> =
        WeChatToolExt2.listDistinctValues(list)

    fun listTakeOf(list: List<Any?>, n: Int): List<Any?> =
        WeChatToolExt2.listTakeOf(list, n)

    fun listDropOf(list: List<Any?>, n: Int): List<Any?> =
        WeChatToolExt2.listDropOf(list, n)

    fun listChunkedOf(list: List<Any?>, size: Int): List<List<Any?>> =
        WeChatToolExt2.listChunkedOf(list, size)

    fun listFilterContains(list: List<Any?>, keyword: String): List<String> =
        WeChatToolExt2.listFilterContains(list, keyword)

    fun listRandomItem(list: List<Any?>): Any? =
        WeChatToolExt2.listRandomItem(list)

    fun listShuffledOf(list: List<Any?>): List<Any?> =
        WeChatToolExt2.listShuffledOf(list)

    fun listCountValue(list: List<Any?>, value: Any?): Int =
        WeChatToolExt2.listCountValue(list, value)

    fun listColumnOf(maps: List<Map<String, Any?>>, key: String): List<Any?> =
        WeChatToolExt2.listColumnOf(maps, key)

    fun listSortMapsByKey(maps: List<Map<String, Any?>>, key: String, desc: Boolean): List<Map<String, Any?>> =
        WeChatToolExt2.listSortMapsByKey(maps, key, desc)

    fun listFilterMaps(maps: List<Map<String, Any?>>, key: String, value: String): List<Map<String, Any?>> =
        WeChatToolExt2.listFilterMaps(maps, key, value)

    fun mapGetString(map: Map<String, Any?>, key: String, def: String): String =
        WeChatToolExt2.mapGetString(map, key, def)

    fun mapGetInt(map: Map<String, Any?>, key: String, def: Int): Int =
        WeChatToolExt2.mapGetInt(map, key, def)

    fun mapGetLong(map: Map<String, Any?>, key: String, def: Long): Long =
        WeChatToolExt2.mapGetLong(map, key, def)

    fun mapGetDouble(map: Map<String, Any?>, key: String, def: Double): Double =
        WeChatToolExt2.mapGetDouble(map, key, def)

    fun mapGetBoolean(map: Map<String, Any?>, key: String, def: Boolean): Boolean =
        WeChatToolExt2.mapGetBoolean(map, key, def)

    fun mapHasKey(map: Map<String, Any?>, key: String): Boolean =
        WeChatToolExt2.mapHasKey(map, key)

    fun mapKeysOf(map: Map<String, Any?>): List<String> =
        WeChatToolExt2.mapKeysOf(map)

    fun mapSizeOf(map: Map<String, Any?>): Int =
        WeChatToolExt2.mapSizeOf(map)

    fun jsonGetStr(text: String, key: String, def: String): String =
        WeChatToolExt2.jsonGetStr(text, key, def)

    fun jsonGetIntValue(text: String, key: String, def: Int): Int =
        WeChatToolExt2.jsonGetIntValue(text, key, def)

    fun jsonGetLongValue(text: String, key: String, def: Long): Long =
        WeChatToolExt2.jsonGetLongValue(text, key, def)

    fun jsonGetDoubleValue(text: String, key: String, def: Double): Double =
        WeChatToolExt2.jsonGetDoubleValue(text, key, def)

    fun jsonGetBoolValue(text: String, key: String, def: Boolean): Boolean =
        WeChatToolExt2.jsonGetBoolValue(text, key, def)

    fun jsonGetObjText(text: String, key: String): String =
        WeChatToolExt2.jsonGetObjText(text, key)

    fun jsonGetArrText(text: String, key: String): String =
        WeChatToolExt2.jsonGetArrText(text, key)

    fun jsonArrLength(arrText: String): Int =
        WeChatToolExt2.jsonArrLength(arrText)

    fun jsonArrItemText(arrText: String, index: Int): String =
        WeChatToolExt2.jsonArrItemText(arrText, index)

    fun jsonArrToStrList(arrText: String): List<String> =
        WeChatToolExt2.jsonArrToStrList(arrText)

    fun jsonKeysOf(text: String): List<String> =
        WeChatToolExt2.jsonKeysOf(text)

    fun jsonHasKey(text: String, key: String): Boolean =
        WeChatToolExt2.jsonHasKey(text, key)

    fun jsonIsValid(text: String): Boolean =
        WeChatToolExt2.jsonIsValid(text)

    fun jsonPretty(text: String): String =
        WeChatToolExt2.jsonPretty(text)

    fun jsonGetPath(text: String, path: String): String =
        WeChatToolExt2.jsonGetPath(text, path)

    fun jsonRemoveKey(text: String, key: String): String =
        WeChatToolExt2.jsonRemoveKey(text, key)

    fun jsonPutValue(text: String, key: String, value: String): String =
        WeChatToolExt2.jsonPutValue(text, key, value)

    fun jsonMerge(a: String, b: String): String =
        WeChatToolExt2.jsonMerge(a, b)

    fun jsonFlatten(text: String): Map<String, Any?>? =
        WeChatToolExt2.jsonFlatten(text)

    fun fileLineCount(path: String): Int =
        WeChatToolExt2.fileLineCount(path)

    fun fileReadLines(path: String): List<String> =
        WeChatToolExt2.fileReadLines(path)

    fun fileReadFirstLines(path: String, n: Int): List<String> =
        WeChatToolExt2.fileReadFirstLines(path, n)

    fun fileReadLastLines(path: String, n: Int): List<String> =
        WeChatToolExt2.fileReadLastLines(path, n)

    fun fileTreeSize(path: String): Long =
        WeChatToolExt2.fileTreeSize(path)

    fun fileCountInTree(path: String, recursive: Boolean): Int =
        WeChatToolExt2.fileCountInTree(path, recursive)

    fun fileListByExt(dir: String, ext: String): List<String> =
        WeChatToolExt2.fileListByExt(dir, ext)

    fun fileListSortedByTime(dir: String, newestFirst: Boolean): List<String> =
        WeChatToolExt2.fileListSortedByTime(dir, newestFirst)

    fun fileNewestInDir(dir: String): String =
        WeChatToolExt2.fileNewestInDir(dir)

    fun fileOldestInDir(dir: String): String =
        WeChatToolExt2.fileOldestInDir(dir)

    fun fileFindByName(dir: String, namePart: String, recursive: Boolean): List<String> =
        WeChatToolExt2.fileFindByName(dir, namePart, recursive)

    fun fileMimeType(path: String): String =
        WeChatToolExt2.fileMimeType(path)

    fun fileIsEmptyFile(path: String): Boolean =
        WeChatToolExt2.fileIsEmptyFile(path)

    fun fileParentPath(path: String): String =
        WeChatToolExt2.fileParentPath(path)

    fun fileNameNoExt(path: String): String =
        WeChatToolExt2.fileNameNoExt(path)

    fun fileToBase64(path: String): String =
        WeChatToolExt2.fileToBase64(path)

    fun fileWriteBase64(path: String, base64: String): Boolean =
        WeChatToolExt2.fileWriteBase64(path, base64)

    fun fileAppendLine(path: String, line: String): Boolean =
        WeChatToolExt2.fileAppendLine(path, line)

    fun fileCopyDir(src: String, dst: String): Boolean =
        WeChatToolExt2.fileCopyDir(src, dst)

    fun fileHumanSize(path: String): String =
        WeChatToolExt2.fileHumanSize(path)

    fun fileTouch(path: String): Boolean =
        WeChatToolExt2.fileTouch(path)

    fun fileSetModified(path: String, ms: Long): Boolean =
        WeChatToolExt2.fileSetModified(path, ms)

    fun zipEntryList(zipPath: String): List<String> =
        WeChatToolExt2.zipEntryList(zipPath)

    fun zipEntryCount(zipPath: String): Int =
        WeChatToolExt2.zipEntryCount(zipPath)

    fun colorParse(hex: String): Int =
        WeChatToolExt2.colorParse(hex)

    fun colorToHex(color: Int): String =
        WeChatToolExt2.colorToHex(color)

    fun colorRedOf(color: Int): Int =
        WeChatToolExt2.colorRedOf(color)

    fun colorGreenOf(color: Int): Int =
        WeChatToolExt2.colorGreenOf(color)

    fun colorBlueOf(color: Int): Int =
        WeChatToolExt2.colorBlueOf(color)

    fun colorAlphaOf(color: Int): Int =
        WeChatToolExt2.colorAlphaOf(color)

    fun colorArgbOf(a: Int, r: Int, g: Int, b: Int): Int =
        WeChatToolExt2.colorArgbOf(a, r, g, b)

    fun colorRgbOf(r: Int, g: Int, b: Int): Int =
        WeChatToolExt2.colorRgbOf(r, g, b)

    fun colorBlend(c1: Int, c2: Int, ratio: Double): Int =
        WeChatToolExt2.colorBlend(c1, c2, ratio)

    fun colorDarken(color: Int, factor: Double): Int =
        WeChatToolExt2.colorDarken(color, factor)

    fun colorLighten(color: Int, factor: Double): Int =
        WeChatToolExt2.colorLighten(color, factor)

    fun colorWithAlpha(color: Int, alpha: Int): Int =
        WeChatToolExt2.colorWithAlpha(color, alpha)

    fun colorIsDark(color: Int): Boolean =
        WeChatToolExt2.colorIsDark(color)

    fun textSha512(text: String): String =
        WeChatToolExt2.textSha512(text)

    fun fileSha512(path: String): String =
        WeChatToolExt2.fileSha512(path)

    fun textHmacSha256(text: String, key: String): String =
        WeChatToolExt2.textHmacSha256(text, key)

    fun textCrc32(text: String): Long =
        WeChatToolExt2.textCrc32(text)

    fun fileCrc32(path: String): Long =
        WeChatToolExt2.fileCrc32(path)

    fun textHexEncode(text: String): String =
        WeChatToolExt2.textHexEncode(text)

    fun textHexDecode(hex: String): String =
        WeChatToolExt2.textHexDecode(hex)

    fun textGzipBase64(text: String): String =
        WeChatToolExt2.textGzipBase64(text)

    fun textUngzipBase64(base64: String): String =
        WeChatToolExt2.textUngzipBase64(base64)

    fun textAesEncrypt(text: String, password: String): String =
        WeChatToolExt2.textAesEncrypt(text, password)

    fun textAesDecrypt(base64: String, password: String): String =
        WeChatToolExt2.textAesDecrypt(base64, password)

    fun imageWidthOf(path: String): Int =
        WeChatToolExt2.imageWidthOf(path)

    fun imageHeightOf(path: String): Int =
        WeChatToolExt2.imageHeightOf(path)

    fun imageMimeOf(path: String): String =
        WeChatToolExt2.imageMimeOf(path)

    fun imageScaleToFile(src: String, dst: String, maxSize: Int, quality: Int): Boolean =
        WeChatToolExt2.imageScaleToFile(src, dst, maxSize, quality)

    fun imageRotateToFile(src: String, dst: String, degrees: Int, quality: Int): Boolean =
        WeChatToolExt2.imageRotateToFile(src, dst, degrees, quality)

    fun getSelfNickname(): String =
        WeChatHostExt.selfNickname()

    fun getSelfGender(): Int =
        WeChatHostExt.selfGender()

    fun getSelfGenderText(): String =
        WeChatHostExt.selfGenderText()

    fun getSelfSignature(): String =
        WeChatHostExt.selfSignature()

    fun getSelfCity(): String =
        WeChatHostExt.selfCity()

    fun getSelfProvince(): String =
        WeChatHostExt.selfProvince()

    fun getSelfCountryCode(): String =
        WeChatHostExt.selfCountryCode()

    fun getSelfAvatarUrl(): String =
        WeChatHostExt.selfAvatarUrl()

    fun getSelfAvatarSmallUrl(): String =
        WeChatHostExt.selfAvatarUrlSmall()

    fun getSelfDisplayName(): String =
        WeChatHostExt.selfDisplayName()

    fun getSelfConfigValue(key: Int): Any? =
        WeChatHostExt.selfConfigValue(key)

    fun isGroupTalker(talker: String): Boolean =
        WeChatHostExt.isGroupTalker(talker)

    fun isImChatroomTalker(talker: String): Boolean =
        WeChatHostExt.isImChatroomTalker(talker)

    fun isOpenImTalker(talker: String): Boolean =
        WeChatHostExt.isOpenImTalker(talker)

    fun isFileHelperTalker(talker: String): Boolean =
        WeChatHostExt.isFileHelperTalker(talker)

    fun isSystemTalker(talker: String): Boolean =
        WeChatHostExt.isSystemTalker(talker)

    fun isPrivateTalker(talker: String): Boolean =
        WeChatHostExt.isPrivateTalker(talker)

    fun getTalkerType(talker: String): String =
        WeChatHostExt.talkerType(talker)

    fun getCurrentChatType(): String =
        WeChatHostExt.currentChatType()

    fun querySqlCount(sql: String): Int =
        WeChatHostExt.querySqlCount(sql)

    fun querySqlFirstValue(sql: String): String =
        WeChatHostExt.querySqlFirstValue(sql)

    fun querySqlColumn(sql: String): List<String> =
        WeChatHostExt.querySqlColumn(sql)

    fun querySnsSqlCount(sql: String): Int =
        WeChatHostExt.querySnsSqlCount(sql)

    fun querySnsSqlFirstValue(sql: String): String =
        WeChatHostExt.querySnsSqlFirstValue(sql)

    fun querySnsSqlColumn(sql: String): List<String> =
        WeChatHostExt.querySnsSqlColumn(sql)

    fun isMainThread(): Boolean =
        WeChatHostExt.isMainThread()

    fun getCurrentThreadName(): String =
        WeChatHostExt.currentThreadName()

    fun getActiveThreadCount(): Int =
        WeChatHostExt.activeThreadCount()

    // ===== 第十四批:core 委托(生成,按域分节见 docs/API.md) =====

    fun getMsgQuoteSvrId(msgId: Long): Long =
        WeChatMsgFields.msgQuoteSvrId(msgId)

    fun getMsgQuoteSource(msgId: Long): String =
        WeChatMsgFields.msgQuoteSource(msgId)

    fun getMsgQuoteTalker(msgId: Long): String =
        WeChatMsgFields.msgQuoteTalker(msgId)

    fun getMsgQuoteSvrIdBySvrId(svrId: Long): Long =
        WeChatMsgFields.msgQuoteSvrIdBySvr(svrId)

    fun getMsgQuoteSourceBySvrId(svrId: Long): String =
        WeChatMsgFields.msgQuoteSourceBySvr(svrId)

    fun getMsgQuoteTalkerBySvrId(svrId: Long): String =
        WeChatMsgFields.msgQuoteTalkerBySvr(svrId)

    fun getMsgPatChatUser(msgId: Long): String =
        WeChatMsgFields.msgPatChatUser(msgId)

    fun getMsgPatReadStatus(msgId: Long): Int =
        WeChatMsgFields.msgPatReadStatus(msgId)

    fun getMsgPatRecordNum(msgId: Long): Int =
        WeChatMsgFields.msgPatRecordNum(msgId)

    fun getMsgPatSvrId(msgId: Long): Long =
        WeChatMsgFields.msgPatSvrId(msgId)

    fun getMsgPatChatUserBySvrId(svrId: Long): String =
        WeChatMsgFields.msgPatChatUserBySvr(svrId)

    fun getMsgPatReadStatusBySvrId(svrId: Long): Int =
        WeChatMsgFields.msgPatReadStatusBySvr(svrId)

    fun getMsgPatRecordNumBySvrId(svrId: Long): Int =
        WeChatMsgFields.msgPatRecordNumBySvr(svrId)

    fun getMsgPatSvrIdBySvrId(svrId: Long): Long =
        WeChatMsgFields.msgPatSvrIdBySvr(svrId)

    fun getMsgXmlTag(msgId: Long, tag: String): String =
        WeChatMsgFields.msgXmlTag(msgId, tag)

    fun getMsgXmlSection(msgId: Long, tag: String): String =
        WeChatMsgFields.msgXmlSection(msgId, tag)

    fun getMsgXmlAttr(msgId: Long, tag: String, attr: String): String =
        WeChatMsgFields.msgXmlAttr(msgId, tag, attr)

    fun getMsgAppTag(msgId: Long, tag: String): String =
        WeChatMsgFields.msgAppTag(msgId, tag)

    fun getMsgXmlTagBySvrId(svrId: Long, tag: String): String =
        WeChatMsgFields.msgXmlTagBySvr(svrId, tag)

    fun getMsgXmlSectionBySvrId(svrId: Long, tag: String): String =
        WeChatMsgFields.msgXmlSectionBySvr(svrId, tag)

    fun getMsgXmlAttrBySvrId(svrId: Long, tag: String, attr: String): String =
        WeChatMsgFields.msgXmlAttrBySvr(svrId, tag, attr)

    fun getMsgAppTagBySvrId(svrId: Long, tag: String): String =
        WeChatMsgFields.msgAppTagBySvr(svrId, tag)

    fun getMsgImageLength(msgId: Long): Long =
        WeChatMsgFields.msgImageLength(msgId)

    fun getMsgImageThumbLength(msgId: Long): Long =
        WeChatMsgFields.msgImageThumbLength(msgId)

    fun getMsgImageThumbWidth(msgId: Long): Int =
        WeChatMsgFields.msgImageThumbWidth(msgId)

    fun getMsgImageThumbHeight(msgId: Long): Int =
        WeChatMsgFields.msgImageThumbHeight(msgId)

    fun getMsgImageEncryVer(msgId: Long): Int =
        WeChatMsgFields.msgImageEncryVer(msgId)

    fun getMsgImageOriginMd5(msgId: Long): String =
        WeChatMsgFields.msgImageOriginMd5(msgId)

    fun getMsgImageHevcMidSize(msgId: Long): Long =
        WeChatMsgFields.msgImageHevcMidSize(msgId)

    fun getMsgImageThumbKey(msgId: Long): String =
        WeChatMsgFields.msgImageThumbKey(msgId)

    fun getMsgSysType(msgId: Long): String =
        WeChatMsgFields.msgSysType(msgId)

    fun getMsgSysTemplate(msgId: Long): String =
        WeChatMsgFields.msgSysTemplate(msgId)

    fun getMsgSysTypeBySvrId(svrId: Long): String =
        WeChatMsgFields.msgSysTypeBySvr(svrId)

    fun getMsgSysTemplateBySvrId(svrId: Long): String =
        WeChatMsgFields.msgSysTemplateBySvr(svrId)

    fun getMsgEmojiMd5(msgId: Long): String =
        WeChatMsgFields.msgEmojiMd5(msgId)

    fun getMsgEmojiMd5BySvrId(svrId: Long): String =
        WeChatMsgFields.msgEmojiMd5BySvr(svrId)

    fun getMsgTalkerId(msgId: Long): Int =
        WeChatMsgFields.msgTalkerId(msgId)

    fun getMsgSeq(msgId: Long): Long =
        WeChatMsgFields.msgSeq(msgId)

    fun getMsgTalkerIdBySvrId(svrId: Long): Int =
        WeChatMsgFields.msgTalkerIdBySvr(svrId)

    fun getMsgSeqBySvrId(svrId: Long): Long =
        WeChatMsgFields.msgSeqBySvr(svrId)

    fun getMsgTransferTransactionId(msgId: Long): String =
        WeChatMsgParse.msgTransferTransactionId(msgId)

    fun getMsgTransferId(msgId: Long): String =
        WeChatMsgParse.msgTransferId(msgId)

    fun getMsgTransferBeginTime(msgId: Long): Long =
        WeChatMsgParse.msgTransferBeginTime(msgId)

    fun getMsgTransferPayer(msgId: Long): String =
        WeChatMsgParse.msgTransferPayer(msgId)

    fun getMsgTransferReceiver(msgId: Long): String =
        WeChatMsgParse.msgTransferReceiver(msgId)

    fun getMsgTransferInvalidTime(msgId: Long): Int =
        WeChatMsgParse.msgTransferInvalidTime(msgId)

    fun getMsgTransferFeeDesc(msgId: Long): String =
        WeChatMsgParse.msgTransferFeeDesc(msgId)

    fun getMsgTransferTotalFee(msgId: Long): Long =
        WeChatMsgParse.msgTransferTotalFee(msgId)

    fun getMsgTransferFeeType(msgId: Long): String =
        WeChatMsgParse.msgTransferFeeType(msgId)

    fun getMsgTransferMemo(msgId: Long): String =
        WeChatMsgParse.msgTransferMemo(msgId)

    fun getMsgTransferPaySubtype(msgId: Long): Int =
        WeChatMsgParse.msgTransferPaySubtype(msgId)

    fun getMsgTransferTransactionIdBySvrId(svrId: Long): String =
        WeChatMsgParse.msgTransferTransactionIdBySvr(svrId)

    fun getMsgTransferIdBySvrId(svrId: Long): String =
        WeChatMsgParse.msgTransferIdBySvr(svrId)

    fun getMsgTransferBeginTimeBySvrId(svrId: Long): Long =
        WeChatMsgParse.msgTransferBeginTimeBySvr(svrId)

    fun getMsgTransferPayerBySvrId(svrId: Long): String =
        WeChatMsgParse.msgTransferPayerBySvr(svrId)

    fun getMsgTransferReceiverBySvrId(svrId: Long): String =
        WeChatMsgParse.msgTransferReceiverBySvr(svrId)

    fun getMsgTransferInvalidTimeBySvrId(svrId: Long): Int =
        WeChatMsgParse.msgTransferInvalidTimeBySvr(svrId)

    fun getMsgTransferFeeDescBySvrId(svrId: Long): String =
        WeChatMsgParse.msgTransferFeeDescBySvr(svrId)

    fun getMsgTransferTotalFeeBySvrId(svrId: Long): Long =
        WeChatMsgParse.msgTransferTotalFeeBySvr(svrId)

    fun getMsgTransferFeeTypeBySvrId(svrId: Long): String =
        WeChatMsgParse.msgTransferFeeTypeBySvr(svrId)

    fun getMsgTransferMemoBySvrId(svrId: Long): String =
        WeChatMsgParse.msgTransferMemoBySvr(svrId)

    fun getMsgTransferPaySubtypeBySvrId(svrId: Long): Int =
        WeChatMsgParse.msgTransferPaySubtypeBySvr(svrId)

    fun getMsgTransferMap(msgId: Long): Map<String, Any?>? =
        WeChatMsgParse.msgTransferMap(msgId)

    fun getMsgTransferMapBySvrId(svrId: Long): Map<String, Any?>? =
        WeChatMsgParse.msgTransferMapBySvr(svrId)

    fun getMsgRedPacketSendId(msgId: Long): String =
        WeChatMsgParse.msgRedPacketSendId(msgId)

    fun getMsgRedPacketNativeUrl(msgId: Long): String =
        WeChatMsgParse.msgRedPacketNativeUrl(msgId)

    fun getMsgRedPacketType(msgId: Long): Int =
        WeChatMsgParse.msgRedPacketType(msgId)

    fun getMsgRedPacketChannelId(msgId: Long): Int =
        WeChatMsgParse.msgRedPacketChannelId(msgId)

    fun getMsgRedPacketSceneId(msgId: Long): Int =
        WeChatMsgParse.msgRedPacketSceneId(msgId)

    fun getMsgRedPacketWish(msgId: Long): String =
        WeChatMsgParse.msgRedPacketWish(msgId)

    fun getMsgRedPacketSenderTitle(msgId: Long): String =
        WeChatMsgParse.msgRedPacketSenderTitle(msgId)

    fun getMsgRedPacketHeadImgUrl(msgId: Long): String =
        WeChatMsgParse.msgRedPacketHeadImgUrl(msgId)

    fun getMsgRedPacketSendIdBySvrId(svrId: Long): String =
        WeChatMsgParse.msgRedPacketSendIdBySvr(svrId)

    fun getMsgRedPacketNativeUrlBySvrId(svrId: Long): String =
        WeChatMsgParse.msgRedPacketNativeUrlBySvr(svrId)

    fun getMsgRedPacketTypeBySvrId(svrId: Long): Int =
        WeChatMsgParse.msgRedPacketTypeBySvr(svrId)

    fun getMsgRedPacketChannelIdBySvrId(svrId: Long): Int =
        WeChatMsgParse.msgRedPacketChannelIdBySvr(svrId)

    fun getMsgRedPacketSceneIdBySvrId(svrId: Long): Int =
        WeChatMsgParse.msgRedPacketSceneIdBySvr(svrId)

    fun getMsgRedPacketWishBySvrId(svrId: Long): String =
        WeChatMsgParse.msgRedPacketWishBySvr(svrId)

    fun getMsgRedPacketSenderTitleBySvrId(svrId: Long): String =
        WeChatMsgParse.msgRedPacketSenderTitleBySvr(svrId)

    fun getMsgRedPacketHeadImgUrlBySvrId(svrId: Long): String =
        WeChatMsgParse.msgRedPacketHeadImgUrlBySvr(svrId)

    fun getMsgRedPacketMap(msgId: Long): Map<String, Any?>? =
        WeChatMsgParse.msgRedPacketMap(msgId)

    fun getMsgRedPacketMapBySvrId(svrId: Long): Map<String, Any?>? =
        WeChatMsgParse.msgRedPacketMapBySvr(svrId)

    fun countMessagesByTypeSince(talker: String, type: Int, sinceMs: Long): Int =
        WeChatMsgCombo.countMessagesByTypeSince(talker, type, sinceMs)

    fun getMessagesByTypeSince(talker: String, type: Int, sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getMessagesByTypeSince(talker, type, sinceMs, limit)

    fun countMessagesByTypeBetween(talker: String, type: Int, startMs: Long, endMs: Long): Int =
        WeChatMsgCombo.countMessagesByTypeBetween(talker, type, startMs, endMs)

    fun getMessagesByTypeBetween(talker: String, type: Int, startMs: Long, endMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getMessagesByTypeBetween(talker, type, startMs, endMs, limit)

    fun countAllMessagesByTypeSince(type: Int, sinceMs: Long): Int =
        WeChatMsgCombo.countAllMessagesByTypeSince(type, sinceMs)

    fun getAllMessagesByTypeSince(type: Int, sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getAllMessagesByTypeSince(type, sinceMs, limit)

    fun countMessagesFromSenderByType(talker: String, wxid: String, type: Int): Int =
        WeChatMsgCombo.countMessagesBySenderAndType(talker, wxid, type)

    fun getMessagesFromSenderByType(talker: String, wxid: String, type: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getMessagesBySenderAndType(talker, wxid, type, limit)

    fun countSentMessagesByType(type: Int): Int =
        WeChatMsgCombo.countSentMessagesByType(type)

    fun getSentMessagesByType(type: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getSentMessagesByType(type, limit)

    fun countReceivedMessagesByType(type: Int): Int =
        WeChatMsgCombo.countReceivedMessagesByType(type)

    fun getReceivedMessagesByType(type: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getReceivedMessagesByType(type, limit)

    fun countMyMessagesByType(talker: String, type: Int): Int =
        WeChatMsgCombo.countMyMessagesByType(talker, type)

    fun countTheirMessagesByType(talker: String, type: Int): Int =
        WeChatMsgCombo.countTheirMessagesByType(talker, type)

    fun searchMessagesByType(keyword: String, type: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.searchMessagesByType(keyword, type, limit)

    fun searchMessagesInTalkerByType(talker: String, keyword: String, type: Int, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.searchMessagesInTalkerByType(talker, keyword, type, limit)

    fun countKeywordMessagesByType(talker: String, keyword: String, type: Int): Int =
        WeChatMsgCombo.countKeywordMessagesByType(talker, keyword, type)

    fun getImageMessagesBetween(talker: String, startMs: Long, endMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getImageMessagesBetween(talker, startMs, endMs, limit)

    fun countImageMessagesBetween(talker: String, startMs: Long, endMs: Long): Int =
        WeChatMsgCombo.countImageMessagesBetween(talker, startMs, endMs)

    fun getVideoMessagesBetween(talker: String, startMs: Long, endMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getVideoMessagesBetween(talker, startMs, endMs, limit)

    fun countVideoMessagesBetween(talker: String, startMs: Long, endMs: Long): Int =
        WeChatMsgCombo.countVideoMessagesBetween(talker, startMs, endMs)

    fun getVoiceMessagesBetween(talker: String, startMs: Long, endMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getVoiceMessagesBetween(talker, startMs, endMs, limit)

    fun countVoiceMessagesBetween(talker: String, startMs: Long, endMs: Long): Int =
        WeChatMsgCombo.countVoiceMessagesBetween(talker, startMs, endMs)

    fun countSentMessagesSince(sinceMs: Long): Int =
        WeChatMsgCombo.countSentMessagesSince(sinceMs)

    fun getSentMessagesSince(sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getSentMessagesSince(sinceMs, limit)

    fun countReceivedMessagesSince(sinceMs: Long): Int =
        WeChatMsgCombo.countReceivedMessagesSince(sinceMs)

    fun getReceivedMessagesSince(sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getReceivedMessagesSince(sinceMs, limit)

    fun getMyMessagesSince(talker: String, sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getMyMessagesSince(talker, sinceMs, limit)

    fun countMyMessagesSince(talker: String, sinceMs: Long): Int =
        WeChatMsgCombo.countMyMessagesSince(talker, sinceMs)

    fun getTheirMessagesSince(talker: String, sinceMs: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getTheirMessagesSince(talker, sinceMs, limit)

    fun countTheirMessagesSince(talker: String, sinceMs: Long): Int =
        WeChatMsgCombo.countTheirMessagesSince(talker, sinceMs)

    fun getAtMeMessages(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getAtMeMessages(talker, limit)

    fun countAtMeMessages(talker: String): Int =
        WeChatMsgCombo.countAtMeMessages(talker)

    fun getAllAtMeMessages(limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getAllAtMeMessages(limit)

    fun getMessagesBeforeId(talker: String, msgId: Long, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getMessagesBeforeId(talker, msgId, limit)

    fun getKeywordNthMessage(talker: String, keyword: String, n: Int): MsgInfoBean? =
        WeChatMsgCombo.getKeywordNthMessage(talker, keyword, n)

    fun getKeywordMessageIds(talker: String, keyword: String, limit: Int): List<Long> =
        WeChatMsgCombo.getKeywordMessageIds(talker, keyword, limit)

    fun searchSentMessages(keyword: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.searchSentMessages(keyword, limit)

    fun exportMessagesTextRange(talker: String, startMs: Long, endMs: Long, limit: Int): String =
        WeChatMsgCombo.exportMessagesTextRange(talker, startMs, endMs, limit)

    fun exportMessagesTextByType(talker: String, type: Int, limit: Int): String =
        WeChatMsgCombo.exportMessagesTextByType(talker, type, limit)

    fun exportMessagesTextSince(talker: String, sinceMs: Long, limit: Int): String =
        WeChatMsgCombo.exportMessagesTextSince(talker, sinceMs, limit)

    fun getGroupTopSpeakersSince(roomId: String, sinceMs: Long, limit: Int): List<Map<String, Any?>> =
        WeChatMsgCombo.getGroupTopSpeakersSince(roomId, sinceMs, limit)

    fun getGroupMemberMessageCountSince(roomId: String, wxid: String, sinceMs: Long): Int =
        WeChatMsgCombo.getGroupMemberMessageCountSince(roomId, wxid, sinceMs)

    fun getAllMessageCountByDay(days: Int): List<Map<String, Any?>> =
        WeChatMsgCombo.getAllMessageCountByDay(days)

    fun getAllMessageCountByMonth(): List<Map<String, Any?>> =
        WeChatMsgCombo.getAllMessageCountByMonth()

    fun countMessagesThisYear(): Int =
        WeChatMsgCombo.countMessagesThisYear()

    fun countMessagesThisYearIn(talker: String): Int =
        WeChatMsgCombo.countMessagesThisYearIn(talker)

    fun getMessagesThisYear(talker: String, limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getMessagesThisYearList(talker, limit)

    fun getAllMessagesThisWeek(limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getAllMessagesThisWeek(limit)

    fun getAllMessagesThisMonth(limit: Int): List<MsgInfoBean> =
        WeChatMsgCombo.getAllMessagesThisMonth(limit)

    fun getMessageCountByWeekday(talker: String): List<Map<String, Any?>> =
        WeChatMsgCombo.getMessageCountByWeekday(talker)

    fun getBusiestWeekday(talker: String): Int =
        WeChatMsgCombo.getBusiestWeekday(talker)

    fun getDistinctMsgTypes(talker: String): List<Int> =
        WeChatMsgCombo.getDistinctMsgTypes(talker)

    fun countDistinctMsgTypes(talker: String): Int =
        WeChatMsgCombo.countDistinctMsgTypes(talker)

    fun getDistinctSenders(roomId: String): List<String> =
        WeChatMsgCombo.getDistinctSenders(roomId)

    fun countDistinctSenders(roomId: String): Int =
        WeChatMsgCombo.countDistinctSenders(roomId)

    fun getShortestMessage(talker: String): MsgInfoBean? =
        WeChatMsgCombo.getShortestMessage(talker)

    fun getTopTalkersSince(sinceMs: Long, limit: Int): List<Map<String, Any?>> =
        WeChatMsgCombo.getTopTalkersSince(sinceMs, limit)

    fun getSnsByUserAndType(userName: String, contentType: Int, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsByUserAndType(userName, contentType, limit)

    fun countSnsByUserAndType(userName: String, contentType: Int): Int =
        WeChatSnsCombo.countSnsByUserAndType(userName, contentType)

    fun getSnsByUserSince(userName: String, sinceSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsByUserSince(userName, sinceSec, limit)

    fun getSnsByUserBetween(userName: String, startSec: Long, endSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsByUserBetween(userName, startSec, endSec, limit)

    fun countSnsByUserBetween(userName: String, startSec: Long, endSec: Long): Int =
        WeChatSnsCombo.countSnsByUserBetween(userName, startSec, endSec)

    fun searchSnsByUserAndKeyword(userName: String, keyword: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.searchSnsByUserAndKeyword(userName, keyword, limit)

    fun searchSnsByKeywordAndType(keyword: String, contentType: Int, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.searchSnsByKeywordAndType(keyword, contentType, limit)

    fun countSnsByContentType(contentType: Int): Int =
        WeChatSnsCombo.countSnsByContentType(contentType)

    fun getSnsByTypeBetween(contentType: Int, startSec: Long, endSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsByTypeBetween(contentType, startSec, endSec, limit)

    fun getSnsListBefore(beforeSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsListBefore(beforeSec, limit)

    fun getSnsByUserBefore(userName: String, beforeSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsByUserBefore(userName, beforeSec, limit)

    fun getCachedSnsBefore(beforeSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getCachedSnsBefore(beforeSec, limit)

    fun getMySnsComments(limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getMySnsComments(limit)

    fun countMySnsComments(): Int =
        WeChatSnsCombo.countMySnsComments()

    fun getMySnsLikesGiven(limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getMySnsLikesGiven(limit)

    fun getMyLikedSnsList(limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getMyLikedSnsList(limit)

    fun getTopLikersOfMe(limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getTopLikersOfMe(limit)

    fun getTopCommentersOfMe(limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getTopCommentersOfMe(limit)

    fun getLikesReceivedFrom(userName: String): Int =
        WeChatSnsCombo.getLikesReceivedFrom(userName)

    fun getCommentCountWith(userName: String): Int =
        WeChatSnsCombo.getCommentCountWith(userName)

    fun getSnsCommentsReceivedList(limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsCommentsReceivedList(limit)

    fun getSnsLikesReceivedList(limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsLikesReceivedList(limit)

    fun getSnsCommentMapById(commentSvrId: Long): Map<String, Any?>? =
        WeChatSnsCombo.getSnsCommentMapById(commentSvrId)

    fun getSnsCommentFieldById(commentSvrId: Long, field: String): Any? =
        WeChatSnsCombo.getSnsCommentFieldById(commentSvrId, field)

    fun getSnsCommentTextById(commentSvrId: Long): String =
        WeChatSnsCombo.getSnsCommentTextById(commentSvrId)

    fun getSnsCommentAuthorById(commentSvrId: Long): String =
        WeChatSnsCombo.getSnsCommentAuthorById(commentSvrId)

    fun getSnsCommentTimeById(commentSvrId: Long): Long =
        WeChatSnsCombo.getSnsCommentTimeById(commentSvrId)

    fun getSnsCommentTypeById(commentSvrId: Long): Int =
        WeChatSnsCombo.getSnsCommentTypeById(commentSvrId)

    fun getSnsIdByCommentId(commentSvrId: Long): Long =
        WeChatSnsCombo.getSnsCommentSnsIdById(commentSvrId)

    fun isSnsCommentLikeById(commentSvrId: Long): Boolean =
        WeChatSnsCombo.isSnsCommentLikeById(commentSvrId)

    fun getSnsCommentTextList(snsId: Long, limit: Int): List<String> =
        WeChatSnsCombo.getSnsCommentTextList(snsId, limit)

    fun getCommentsByUserGlobal(userName: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getCommentsByUserGlobal(userName, limit)

    fun countCommentsByUserGlobal(userName: String): Int =
        WeChatSnsCombo.countCommentsByUserGlobal(userName)

    fun getSnsAuthorRanking(limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsAuthorRanking(limit)

    fun getSnsMediaUrlsByUser(userName: String, limit: Int): List<String> =
        WeChatSnsCombo.getSnsMediaUrlsByUser(userName, limit)

    fun getSnsMediaByType(snsId: Long, mediaType: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getSnsMediaByType(snsId, mediaType)

    fun exportSnsTextByUser(userName: String, limit: Int): String =
        WeChatSnsCombo.exportSnsTextByUser(userName, limit)

    fun getCachedSnsBetween(startSec: Long, endSec: Long, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getCachedSnsBetween(startSec, endSec, limit)

    fun searchCachedSnsByUser(userName: String, keyword: String, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.searchCachedSnsByUser(userName, keyword, limit)

    fun getDeletedSnsCountByUser(userName: String): Int =
        WeChatSnsCombo.getDeletedSnsCountByUser(userName)

    fun getCachedSnsByUserAndType(userName: String, contentType: Int, limit: Int): List<Map<String, Any?>> =
        WeChatSnsCombo.getCachedSnsByUserAndType(userName, contentType, limit)

    fun exportCachedSnsText(limit: Int): String =
        WeChatSnsCombo.exportCachedSnsText(limit)

    fun getGroupField(roomId: String, field: String): Any? =
        WeChatContactExt.groupField(roomId, field)

    fun getGroupsOfMemberInfos(wxid: String, limit: Int): List<GroupInfo> =
        WeChatContactExt.getGroupsOfMemberInfos(wxid, limit)

    fun getChatroomsSortedByMemberCount(limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getChatroomsSortedByMemberCount(limit)

    fun getGroupsByMemberCountRange(minCount: Int, maxCount: Int, limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getGroupsByMemberCountRange(minCount, maxCount, limit)

    fun getContactsByType(type: Int, limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getContactsByType(type, limit)

    fun countContactsByType(type: Int): Int =
        WeChatContactExt.countContactsByType(type)

    fun getLabelMembersInfo(labelId: Int, limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getLabelMembersInfo(labelId, limit)

    fun getFriendsByCommonGroupCount(limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getFriendsByCommonGroupCount(limit)

    fun getGroupMembersRankedByMsgCount(roomId: String, limit: Int): List<Map<String, Any?>> =
        WeChatContactExt.getGroupMembersRankedByMsgCount(roomId, limit)

    fun getConversationUnreadCount(talker: String): Int =
        WeChatConversationExt.conversationUnreadCount(talker)

    fun getConversationTime(talker: String): Long =
        WeChatConversationExt.conversationTime(talker)

    fun getConversationAttrFlag(talker: String): Int =
        WeChatConversationExt.conversationAttrFlag(talker)

    fun getConversationMap(talker: String): Map<String, Any?>? =
        WeChatConversationExt.conversationMap(talker)

    fun countUnreadGroupConversations(): Int =
        WeChatConversationExt.countUnreadGroupConversations()

    fun countUnreadPrivateConversations(): Int =
        WeChatConversationExt.countUnreadPrivateConversations()

    fun countUnreadOfficialConversations(): Int =
        WeChatConversationExt.countUnreadOfficialConversations()

    fun getTotalGroupUnread(): Int =
        WeChatConversationExt.getTotalGroupUnread()

    fun getTotalPrivateUnread(): Int =
        WeChatConversationExt.getTotalPrivateUnread()

    fun getUnreadTalkers(limit: Int): List<String> =
        WeChatConversationExt.getUnreadTalkers(limit)

    fun getConversationListByKind(kind: String, limit: Int): List<Map<String, Any?>> =
        WeChatConversationExt.getConversationListByKind(kind, limit)

    fun getUnreadConversationMaps(limit: Int): List<Map<String, Any?>> =
        WeChatConversationExt.getUnreadConversationMaps(limit)

    fun getViewRight(view: Any?): Int =
        WeChatUiTools.getViewRight(view)

    fun getViewBottom(view: Any?): Int =
        WeChatUiTools.getViewBottom(view)

    fun getViewPivotX(view: Any?): Float =
        WeChatUiTools.getViewPivotX(view)

    fun getViewPivotY(view: Any?): Float =
        WeChatUiTools.getViewPivotY(view)

    fun setViewPivot(view: Any?, x: Float, y: Float): Boolean =
        WeChatUiTools.setViewPivot(view, x, y)

    fun getViewTranslationX(view: Any?): Float =
        WeChatUiTools.getViewTranslationX(view)

    fun getViewTranslationY(view: Any?): Float =
        WeChatUiTools.getViewTranslationY(view)

    fun getViewScaleX(view: Any?): Float =
        WeChatUiTools.getViewScaleX(view)

    fun getViewScaleY(view: Any?): Float =
        WeChatUiTools.getViewScaleY(view)

    fun getViewRotationXValue(view: Any?): Float =
        WeChatUiTools.getViewRotationXValue(view)

    fun setViewRotationXValue(view: Any?, deg: Float): Boolean =
        WeChatUiTools.setViewRotationXValue(view, deg)

    fun getViewRotationYValue(view: Any?): Float =
        WeChatUiTools.getViewRotationYValue(view)

    fun setViewRotationYValue(view: Any?, deg: Float): Boolean =
        WeChatUiTools.setViewRotationYValue(view, deg)

    fun getViewElevationPx(view: Any?): Float =
        WeChatUiTools.getViewElevationPx(view)

    fun isViewClickable(view: Any?): Boolean =
        WeChatUiTools.isViewClickable(view)

    fun isViewLongClickable(view: Any?): Boolean =
        WeChatUiTools.isViewLongClickable(view)

    fun setViewLongClickable(view: Any?, value: Boolean): Boolean =
        WeChatUiTools.setViewLongClickable(view, value)

    fun getHintTextColor(view: Any?): Int =
        WeChatUiTools.getHintTextColor(view)

    fun setHintTextColor(view: Any?, color: Int): Boolean =
        WeChatUiTools.setHintTextColor(view, color)

    fun setProgressIndeterminate(view: Any?, value: Boolean): Boolean =
        WeChatUiTools.setProgressIndeterminate(view, value)

    fun isProgressIndeterminate(view: Any?): Boolean =
        WeChatUiTools.isProgressIndeterminate(view)

    fun setProgressMaxValue(view: Any?, max: Int): Boolean =
        WeChatUiTools.setProgressMaxValue(view, max)

    fun getSecondaryProgress(view: Any?): Int =
        WeChatUiTools.getSecondaryProgress(view)

    fun setSecondaryProgress(view: Any?, value: Int): Boolean =
        WeChatUiTools.setSecondaryProgress(view, value)

    fun getImageAlphaValue(view: Any?): Int =
        WeChatUiTools.getImageAlphaValue(view)

    fun setImageAlphaValue(view: Any?, alpha: Int): Boolean =
        WeChatUiTools.setImageAlphaValue(view, alpha)

    fun getChildViews(view: Any?): List<android.view.View> =
        WeChatUiTools.getChildViews(view)

    fun findViewsByText(view: Any?, text: String): List<android.view.View> =
        WeChatUiTools.findViewsByText(view, text)

    fun getActivityTitleText(activity: Any?): String =
        WeChatUiTools.getActivityTitleText(activity)

    fun isActivityFinishingState(activity: Any?): Boolean =
        WeChatUiTools.isActivityFinishingState(activity)

    fun isActivityDestroyedState(activity: Any?): Boolean =
        WeChatUiTools.isActivityDestroyedState(activity)

    fun getTextScaleXValue(view: Any?): Float =
        WeChatUiTools.getTextScaleXValue(view)

    fun setTextScaleXValue(view: Any?, scale: Float): Boolean =
        WeChatUiTools.setTextScaleXValue(view, scale)

    fun getTextLineSpacingMult(view: Any?): Float =
        WeChatUiTools.getTextLineSpacingMult(view)

    fun getEditImeOptions(view: Any?): Int =
        WeChatUiTools.getEditImeOptions(view)

    fun setEditImeOptions(view: Any?, options: Int): Boolean =
        WeChatUiTools.setEditImeOptions(view, options)

    fun createTextView(text: String): android.widget.TextView? =
        WeChatUiBuild.createTextView(text)

    fun createButton(text: String): android.widget.Button? =
        WeChatUiBuild.createButton(text)

    fun createEditText(hint: String): android.widget.EditText? =
        WeChatUiBuild.createEditText(hint)

    fun createImageView(): android.widget.ImageView? =
        WeChatUiBuild.createImageView()

    fun createCheckBox(text: String): android.view.View? =
        WeChatUiBuild.createCheckBox(text)

    fun createSwitchView(text: String): android.view.View? =
        WeChatUiBuild.createSwitchView(text)

    fun createRadioButton(text: String): android.view.View? =
        WeChatUiBuild.createRadioButton(text)

    fun createToggleButton(text: String): android.view.View? =
        WeChatUiBuild.createToggleButton(text)

    fun createSeekBar(): android.view.View? =
        WeChatUiBuild.createSeekBar()

    fun createProgressBar(): android.view.View? =
        WeChatUiBuild.createProgressBar()

    fun createRatingBar(): android.view.View? =
        WeChatUiBuild.createRatingBar()

    fun createSpinner(): android.view.View? =
        WeChatUiBuild.createSpinner()

    fun createListView(): android.view.View? =
        WeChatUiBuild.createListView()

    fun createGridView(): android.view.View? =
        WeChatUiBuild.createGridView()

    fun createScrollView(): android.view.View? =
        WeChatUiBuild.createScrollView()

    fun createHorizontalScrollView(): android.view.View? =
        WeChatUiBuild.createHorizontalScrollView()

    fun createLinearLayout(vertical: Boolean): android.view.View? =
        WeChatUiBuild.createLinearLayout(vertical)

    fun createFrameLayout(): android.view.View? =
        WeChatUiBuild.createFrameLayout()

    fun createRelativeLayout(): android.view.View? =
        WeChatUiBuild.createRelativeLayout()

    fun createRadioGroup(): android.view.View? =
        WeChatUiBuild.createRadioGroup()

    fun createSpaceView(widthDp: Int, heightDp: Int): android.view.View? =
        WeChatUiBuild.createSpaceView(widthDp, heightDp)

    fun createDividerView(color: Int, heightDp: Int): android.view.View? =
        WeChatUiBuild.createDividerView(color, heightDp)

    fun createBadgeView(text: String): android.widget.TextView? =
        WeChatUiBuild.createBadgeView(text)

    fun createRedDotView(): android.view.View? =
        WeChatUiBuild.createRedDotView()

    fun createWebView(): android.webkit.WebView? =
        WeChatUiBuild.createWebView()

    fun setSpinnerItems(view: Any?, items: List<String>): Boolean =
        WeChatUiBuild.setSpinnerItems(view, items)

    fun getSpinnerSelectedIndex(view: Any?): Int =
        WeChatUiBuild.getSpinnerSelectedIndex(view)

    fun setSpinnerSelection(view: Any?, index: Int): Boolean =
        WeChatUiBuild.setSpinnerSelection(view, index)

    fun setListViewItems(view: Any?, items: List<String>): Boolean =
        WeChatUiBuild.setListViewItems(view, items)

    fun setGridViewItems(view: Any?, items: List<String>): Boolean =
        WeChatUiBuild.setGridViewItems(view, items)

    fun loadWebViewUrl(view: Any?, url: String): Boolean =
        WeChatUiBuild.loadWebViewUrl(view, url)

    fun loadWebViewHtml(view: Any?, html: String): Boolean =
        WeChatUiBuild.loadWebViewHtml(view, html)

    fun webViewGoBack(view: Any?): Boolean =
        WeChatUiBuild.webViewGoBack(view)

    fun webViewCanGoBack(view: Any?): Boolean =
        WeChatUiBuild.webViewCanGoBack(view)

    fun webViewReload(view: Any?): Boolean =
        WeChatUiBuild.webViewReload(view)

    fun setWebViewJsEnabled(view: Any?, enabled: Boolean): Boolean =
        WeChatUiBuild.setWebViewJsEnabled(view, enabled)

    fun getWebViewCurrentUrl(view: Any?): String =
        WeChatUiBuild.getWebViewCurrentUrl(view)

    fun getWebViewPageTitle(view: Any?): String =
        WeChatUiBuild.getWebViewPageTitle(view)

    fun setViewLayoutGravity(view: Any?, gravity: Int): Boolean =
        WeChatUiBuild.setViewLayoutGravity(view, gravity)

    fun setViewLayoutGravityName(view: Any?, name: String): Boolean =
        WeChatUiBuild.setViewLayoutGravityName(view, name)

    fun addRelativeLayoutRule(view: Any?, verb: String, subjectId: Int): Boolean =
        WeChatUiBuild.addRelativeLayoutRule(view, verb, subjectId)

    fun getGravityValue(name: String): Int =
        WeChatUiBuild.getGravityValue(name)

    fun getRelativeRuleValue(name: String): Int =
        WeChatUiBuild.getRelativeRuleValue(name)

    fun setTextCompoundDrawableFile(view: Any?, side: String, path: String): Boolean =
        WeChatUiBuild.setTextCompoundDrawableFile(view, side, path)

    fun setTextShadow(view: Any?, radiusDp: Float, dxDp: Float, dyDp: Float, color: Int): Boolean =
        WeChatUiBuild.setTextShadow(view, radiusDp, dxDp, dyDp, color)

    fun setViewTextColorRange(view: Any?, start: Int, end: Int, color: Int): Boolean =
        WeChatUiBuild.setViewTextColorRange(view, start, end, color)

    fun appendStyledText(view: Any?, text: String, color: Int, bold: Boolean): Boolean =
        WeChatUiBuild.appendStyledText(view, text, color, bold)

    fun createTitleBarView(title: String): android.view.View? =
        WeChatUiBuild.createTitleBarView(title)

    fun createSettingRowView(title: String, subtitle: String): android.view.View? =
        WeChatUiBuild.createSettingRowView(title, subtitle)

    fun createSwitchRowView(title: String, checked: Boolean): android.view.View? =
        WeChatUiBuild.createSwitchRowView(title, checked)

    fun createSectionHeaderView(text: String): android.view.View? =
        WeChatUiBuild.createSectionHeaderView(text)

    fun getRowSwitchView(row: Any?): android.view.View? =
        WeChatUiBuild.getRowSwitchView(row)

    fun setImageFromUrl(view: Any?, url: String): Boolean =
        WeChatUiBuild.setImageFromUrl(view, url)

    fun setImageFromBase64(view: Any?, base64: String): Boolean =
        WeChatUiBuild.setImageFromBase64(view, base64)

    fun setImagePlaceholderColor(view: Any?, color: Int): Boolean =
        WeChatUiBuild.setImagePlaceholderColor(view, color)

    fun getFriendSummary(wxid: String): Map<String, Any?>? =
        WeChatHostExt.friendSummary(wxid)

    fun getGroupSummary(roomId: String): Map<String, Any?>? =
        WeChatHostExt.groupSummary(roomId)

    fun getSnsSummary(snsId: Long): Map<String, Any?>? =
        WeChatHostExt.snsSummary(snsId)

    fun getTalkerSummary(talker: String): Map<String, Any?>? =
        WeChatHostExt.talkerSummary(talker)

    fun getSelfSummary(): Map<String, Any?>? =
        WeChatHostExt.selfSummary()

    // ===== 第十四批:手写区(监听器全家桶 / 对话框 / 弹窗 / 定时器 / 服务注册表 / 杂项) =====
    // 监听器与回调一律走 PluginHost.invokePluginMethod 健康路径(同
    // clickListener 的教训:脚本对象转接口在 Android 上 interpreter
    // 为 null 必崩)。回调签名约定与 clickListener 一致:优先带参
    // 签名,逐级回退到无参,插件作者写错形参也不会静默没反应。

    private fun invokeCb(
        method: String,
        vararg attempts: Pair<Array<Any?>, Array<Class<*>>>
    ): Boolean {
        for ((args, types) in attempts) {
            // 三态:0=没这个签名才试下一个;1=已调用;2=签名存在但执行
            // 抛异常——同样算"命中",不能再拿别的签名把副作用重跑一遍
            val st = runCatching {
                PluginHost.invokePluginMethodStrict(pluginId, method, args, types)
            }.getOrDefault(0)
            if (st != 0) return true
        }
        return false
    }

    private fun cbFail(what: String, method: String, t: Throwable) {
        Logger.e("[$pluginId] $what $method 失败", t)
    }

    // ===== 监听器全家桶(与 clickListener 对偶) =====

    /** 长按监听:回调 method(View),回退 method()。返回 true=已消费。 */
    fun longClickListener(method: String): android.view.View.OnLongClickListener =
        android.view.View.OnLongClickListener { v ->
            runCatching {
                invokeCb(
                    method,
                    arrayOf<Any?>(v) to arrayOf(android.view.View::class.java),
                    emptyArray<Any?>() to emptyArray()
                )
            }.getOrElse { cbFail("longClickListener", method, it); false }
        }

    /** 触摸监听:回调 method(View, action, x, y),回退 (View) / ()。 */
    fun touchListener(method: String): android.view.View.OnTouchListener =
        android.view.View.OnTouchListener { v, e ->
            runCatching {
                invokeCb(
                    method,
                    arrayOf<Any?>(v, e.action, e.x, e.y) to
                        arrayOf(
                            android.view.View::class.java, Integer.TYPE,
                            java.lang.Float.TYPE, java.lang.Float.TYPE
                        ),
                    arrayOf<Any?>(v) to arrayOf(android.view.View::class.java),
                    emptyArray<Any?>() to emptyArray()
                )
            }.getOrElse { cbFail("touchListener", method, it); false }
        }

    /** 按键监听:回调 method(View, keyCode),回退 (keyCode) / ()。 */
    fun keyListener(method: String): android.view.View.OnKeyListener =
        android.view.View.OnKeyListener { v, keyCode, _ ->
            runCatching {
                invokeCb(
                    method,
                    arrayOf<Any?>(v, keyCode) to
                        arrayOf(android.view.View::class.java, Integer.TYPE),
                    arrayOf<Any?>(keyCode) to arrayOf(Integer.TYPE),
                    emptyArray<Any?>() to emptyArray()
                )
            }.getOrElse { cbFail("keyListener", method, it); false }
        }

    /** 焦点变化监听:回调 method(View, hasFocus),回退 (hasFocus) / ()。 */
    fun focusChangeListener(method: String): android.view.View.OnFocusChangeListener =
        android.view.View.OnFocusChangeListener { v, hasFocus ->
            runCatching {
                invokeCb(
                    method,
                    arrayOf<Any?>(v, hasFocus) to
                        arrayOf(android.view.View::class.java, java.lang.Boolean.TYPE),
                    arrayOf<Any?>(hasFocus) to arrayOf(java.lang.Boolean.TYPE),
                    emptyArray<Any?>() to emptyArray()
                )
            }.onFailure { cbFail("focusChangeListener", method, it) }
        }

    /** 文本变化监听(afterTextChanged 触发):回调 method(View, text),回退 (text) / ()。 */
    fun textChangeListener(method: String): android.text.TextWatcher =
        object : android.text.TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) {
            }

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) {
            }

            override fun afterTextChanged(s: android.text.Editable?) {
                // TextWatcher 不带 View,回退链只给文本与无参两级
                runCatching {
                    invokeCb(
                        method,
                        arrayOf<Any?>(s?.toString() ?: "") to
                            arrayOf(String::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                }.onFailure { cbFail("textChangeListener", method, it) }
            }
        }

    /** 带 View 的文本变化监听工厂:回调 method(View, text),回退 (text) / ()。 */
    fun textChangeListenerFor(view: android.view.View, method: String): android.text.TextWatcher =
        object : android.text.TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) {
            }

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) {
            }

            override fun afterTextChanged(s: android.text.Editable?) {
                runCatching {
                    invokeCb(
                        method,
                        arrayOf<Any?>(view, s?.toString() ?: "") to
                            arrayOf(android.view.View::class.java, String::class.java),
                        arrayOf<Any?>(s?.toString() ?: "") to
                            arrayOf(String::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                }.onFailure { cbFail("textChangeListenerFor", method, it) }
            }
        }

    /** 勾选变化监听:回调 method(View, checked),回退 (checked) / ()。 */
    fun checkedChangeListener(method: String): android.widget.CompoundButton.OnCheckedChangeListener =
        android.widget.CompoundButton.OnCheckedChangeListener { button, checked ->
            runCatching {
                invokeCb(
                    method,
                    arrayOf<Any?>(button, checked) to
                        arrayOf(android.view.View::class.java, java.lang.Boolean.TYPE),
                    arrayOf<Any?>(checked) to arrayOf(java.lang.Boolean.TYPE),
                    emptyArray<Any?>() to emptyArray()
                )
            }.onFailure { cbFail("checkedChangeListener", method, it) }
        }

    /** 拖动条监听(松手时触发一次):回调 method(View, progress),回退 (progress) / ()。 */
    fun seekBarChangeListener(method: String): android.widget.SeekBar.OnSeekBarChangeListener =
        object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(
                seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean
            ) {
            }

            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) {}

            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) {
                runCatching {
                    invokeCb(
                        method,
                        arrayOf<Any?>(seekBar, seekBar.progress) to
                            arrayOf(android.view.View::class.java, Integer.TYPE),
                        arrayOf<Any?>(seekBar.progress) to arrayOf(Integer.TYPE),
                        emptyArray<Any?>() to emptyArray()
                    )
                }.onFailure { cbFail("seekBarChangeListener", method, it) }
            }
        }

    /** 列表点击监听:回调 method(parentView, position),回退 (position) / ()。 */
    fun itemClickListener(method: String): android.widget.AdapterView.OnItemClickListener =
        android.widget.AdapterView.OnItemClickListener { parent, _, position, _ ->
            runCatching {
                invokeCb(
                    method,
                    arrayOf<Any?>(parent, position) to
                        arrayOf(android.view.View::class.java, Integer.TYPE),
                    arrayOf<Any?>(position) to arrayOf(Integer.TYPE),
                    emptyArray<Any?>() to emptyArray()
                )
            }.onFailure { cbFail("itemClickListener", method, it) }
        }

    /** 列表长按监听:回调 method(parentView, position),回退 (position) / ()。 */
    fun itemLongClickListener(method: String): android.widget.AdapterView.OnItemLongClickListener =
        android.widget.AdapterView.OnItemLongClickListener { parent, _, position, _ ->
            runCatching {
                invokeCb(
                    method,
                    arrayOf<Any?>(parent, position) to
                        arrayOf(android.view.View::class.java, Integer.TYPE),
                    arrayOf<Any?>(position) to arrayOf(Integer.TYPE),
                    emptyArray<Any?>() to emptyArray()
                )
            }.getOrElse { cbFail("itemLongClickListener", method, it); false }
        }

    /** 列表滚动监听(滚动状态落定/滚动中都触发):回调 method(firstVisible, visibleCount, totalCount),回退 ()。 */
    fun scrollChangeListener(method: String): android.widget.AbsListView.OnScrollListener =
        object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(
                view: android.widget.AbsListView, scrollState: Int
            ) {
            }

            override fun onScroll(
                view: android.widget.AbsListView,
                firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int
            ) {
                runCatching {
                    invokeCb(
                        method,
                        arrayOf<Any?>(firstVisibleItem, visibleItemCount, totalItemCount) to
                            arrayOf(Integer.TYPE, Integer.TYPE, Integer.TYPE),
                        emptyArray<Any?>() to emptyArray()
                    )
                }.onFailure { cbFail("scrollChangeListener", method, it) }
            }
        }

    // ===== 对话框(系统 AlertDialog,方法名回调) =====

    private fun dialogActivity(): Activity? = getTopActivity() ?: app() as? Activity

    /** 列表选择框:回调 method(index, text),回退 (index) / (text) / ()。 */
    fun showListDialog(title: String, items: List<String>, method: String): Boolean {
        val act = dialogActivity() ?: return false
        return runCatching {
            val arr = items.toTypedArray()
            android.app.AlertDialog.Builder(act)
                .setTitle(title)
                .setItems(arr) { _, which ->
                    invokeCb(
                        method,
                        arrayOf<Any?>(which, arr.getOrNull(which) ?: "") to
                            arrayOf(Integer.TYPE, String::class.java),
                        arrayOf<Any?>(which) to arrayOf(Integer.TYPE),
                        arrayOf<Any?>(arr.getOrNull(which) ?: "") to
                            arrayOf(String::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                }
                .show()
            true
        }.getOrElse { cbFail("showListDialog", method, it); false }
    }

    /** 单选框(点中即确认并关闭):回调 method(index),回退 (text) / ()。 */
    fun showSingleChoiceDialog(
        title: String, items: List<String>, checkedIndex: Int, method: String
    ): Boolean {
        val act = dialogActivity() ?: return false
        return runCatching {
            val arr = items.toTypedArray()
            android.app.AlertDialog.Builder(act)
                .setTitle(title)
                .setSingleChoiceItems(arr, checkedIndex) { dialog, which ->
                    invokeCb(
                        method,
                        arrayOf<Any?>(which) to arrayOf(Integer.TYPE),
                        arrayOf<Any?>(arr.getOrNull(which) ?: "") to
                            arrayOf(String::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                    runCatching { dialog.dismiss() }
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }.getOrElse { cbFail("showSingleChoiceDialog", method, it); false }
    }

    /** 多选框(带确定键):回调 method(indicesCsv),回退 ()。 */
    fun showMultiChoiceDialog(
        title: String, items: List<String>, method: String
    ): Boolean {
        val act = dialogActivity() ?: return false
        return runCatching {
            val arr = items.toTypedArray()
            val checked = BooleanArray(arr.size)
            android.app.AlertDialog.Builder(act)
                .setTitle(title)
                .setMultiChoiceItems(arr, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                .setPositiveButton("确定") { _, _ ->
                    val csv = checked.indices.filter { checked[it] }.joinToString(",")
                    invokeCb(
                        method,
                        arrayOf<Any?>(csv) to arrayOf(String::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }.getOrElse { cbFail("showMultiChoiceDialog", method, it); false }
    }

    /** 拖动条对话框:回调 method(progress),回退 ()。 */
    fun showSeekBarDialog(
        title: String, max: Int, initial: Int, method: String
    ): Boolean {
        val act = dialogActivity() ?: return false
        return runCatching {
            val ctx = act
            val box = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(48, 24, 48, 8)
            }
            val label = android.widget.TextView(ctx).apply { text = initial.toString() }
            val bar = android.widget.SeekBar(ctx).apply {
                this.max = max
                progress = initial
                setOnSeekBarChangeListener(
                    object : android.widget.SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(
                            sb: android.widget.SeekBar, p: Int, fromUser: Boolean
                        ) {
                            label.text = p.toString()
                        }

                        override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                        override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
                    }
                )
            }
            box.addView(label)
            box.addView(bar)
            android.app.AlertDialog.Builder(act)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("确定") { _, _ ->
                    invokeCb(
                        method,
                        arrayOf<Any?>(bar.progress) to arrayOf(Integer.TYPE),
                        emptyArray<Any?>() to emptyArray()
                    )
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }.getOrElse { cbFail("showSeekBarDialog", method, it); false }
    }

    private val progressDialogs =
        java.util.concurrent.ConcurrentHashMap<Int, android.app.AlertDialog>()
    private val progressViews = java.util.concurrent.ConcurrentHashMap<
        Int, Pair<android.widget.ProgressBar, android.widget.TextView>>()
    private val progressSeq = java.util.concurrent.atomic.AtomicInteger(1)

    /** 进度对话框:返回句柄 id,用 updateProgressDialog / dismissProgressDialog 操作。 */
    fun showProgressDialog(title: String, message: String): Int {
        val act = dialogActivity() ?: return -1
        val id = progressSeq.getAndIncrement()
        return runCatching {
            val ctx = act
            val box = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                setPadding(48, 32, 48, 32)
            }
            val bar = android.widget.ProgressBar(ctx).apply { isIndeterminate = true }
            val label = android.widget.TextView(ctx).apply {
                text = message
                setPadding(32, 8, 0, 0)
            }
            box.addView(bar)
            box.addView(label)
            val dlg = android.app.AlertDialog.Builder(act)
                .setTitle(title)
                .setView(box)
                .setCancelable(false)
                .create()
            progressDialogs[id] = dlg
            progressViews[id] = bar to label
            mainHandler.post { runCatching { dlg.show() } }
            id
        }.getOrElse { Logger.e("[$pluginId] showProgressDialog 失败", it); -1 }
    }

    fun updateProgressDialog(id: Int, progress: Int, message: String): Boolean {
        val views = progressViews[id] ?: return false
        mainHandler.post {
            runCatching {
                views.first.isIndeterminate = false
                views.first.max = 100
                views.first.progress = progress
                if (message.isNotEmpty()) views.second.text = message
            }
        }
        return true
    }

    fun dismissProgressDialog(id: Int): Boolean {
        val dlg = progressDialogs.remove(id) ?: return false
        progressViews.remove(id)
        mainHandler.post { runCatching { dlg.dismiss() } }
        return true
    }

    /** 日期选择框:回调 method(year, month1to12, day),回退 (dateText "yyyy-MM-dd") / ()。 */
    fun showDatePickerDialog(
        year: Int, month: Int, day: Int, method: String
    ): Boolean {
        val act = dialogActivity() ?: return false
        return runCatching {
            android.app.DatePickerDialog(
                act,
                { _, y, m, d ->
                    invokeCb(
                        method,
                        arrayOf<Any?>(y, m + 1, d) to
                            arrayOf(Integer.TYPE, Integer.TYPE, Integer.TYPE),
                        arrayOf<Any?>(
                            "%04d-%02d-%02d".format(y, m + 1, d)
                        ) to arrayOf(String::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                },
                year, month - 1, day
            ).show()
            true
        }.getOrElse { cbFail("showDatePickerDialog", method, it); false }
    }

    /** 时间选择框:回调 method(hour, minute),回退 (timeText "HH:mm") / ()。 */
    fun showTimePickerDialog(hour: Int, minute: Int, method: String): Boolean {
        val act = dialogActivity() ?: return false
        return runCatching {
            android.app.TimePickerDialog(
                act,
                { _, h, m ->
                    invokeCb(
                        method,
                        arrayOf<Any?>(h, m) to arrayOf(Integer.TYPE, Integer.TYPE),
                        arrayOf<Any?>("%02d:%02d".format(h, m)) to
                            arrayOf(String::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                },
                hour, minute, true
            ).show()
            true
        }.getOrElse { cbFail("showTimePickerDialog", method, it); false }
    }

    /** 自定义 View 对话框:确定→okMethod(View)/(),取消→cancelMethod(View)/()。 */
    fun showCustomViewDialog(
        title: String, view: android.view.View, okMethod: String, cancelMethod: String
    ): Boolean {
        val act = dialogActivity() ?: return false
        return runCatching {
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            val builder = android.app.AlertDialog.Builder(act)
                .setTitle(title)
                .setView(view)
            if (okMethod.isNotEmpty()) {
                builder.setPositiveButton("确定") { _, _ ->
                    invokeCb(
                        okMethod,
                        arrayOf<Any?>(view) to arrayOf(android.view.View::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                }
            }
            if (cancelMethod.isNotEmpty()) {
                builder.setNegativeButton("取消") { _, _ ->
                    invokeCb(
                        cancelMethod,
                        arrayOf<Any?>(view) to arrayOf(android.view.View::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                }
            }
            builder.show()
            true
        }.getOrElse { cbFail("showCustomViewDialog", okMethod, it); false }
    }

    /** 底部列表弹窗(窗口贴底的列表选择):回调同 showListDialog。 */
    fun showBottomListDialog(title: String, items: List<String>, method: String): Boolean {
        val act = dialogActivity() ?: return false
        return runCatching {
            val arr = items.toTypedArray()
            val dlg = android.app.AlertDialog.Builder(act)
                .setTitle(title)
                .setItems(arr) { _, which ->
                    invokeCb(
                        method,
                        arrayOf<Any?>(which, arr.getOrNull(which) ?: "") to
                            arrayOf(Integer.TYPE, String::class.java),
                        arrayOf<Any?>(which) to arrayOf(Integer.TYPE),
                        emptyArray<Any?>() to emptyArray()
                    )
                }
                .create()
            dlg.show()
            runCatching { dlg.window?.setGravity(android.view.Gravity.BOTTOM) }
            true
        }.getOrElse { cbFail("showBottomListDialog", method, it); false }
    }

    // ===== 弹出菜单 / 列表浮层 =====

    /** 锚点弹出菜单:回调 method(index, text),回退 (index) / ()。 */
    fun showPopupMenu(
        anchor: android.view.View, items: List<String>, method: String
    ): Boolean {
        val ctx = anchor.context ?: app() ?: return false
        return runCatching {
            val popup = android.widget.PopupMenu(ctx, anchor)
            items.forEachIndexed { idx, label -> popup.menu.add(0, idx, idx, label) }
            popup.setOnMenuItemClickListener { item ->
                invokeCb(
                    method,
                    arrayOf<Any?>(item.itemId, items.getOrNull(item.itemId) ?: "") to
                        arrayOf(Integer.TYPE, String::class.java),
                    arrayOf<Any?>(item.itemId) to arrayOf(Integer.TYPE),
                    emptyArray<Any?>() to emptyArray()
                )
                true
            }
            popup.show()
            true
        }.getOrElse { cbFail("showPopupMenu", method, it); false }
    }

    /** 锚点列表浮层(PopupWindow + ListView):回调 method(index, text),回退 (index) / ()。 */
    fun showListPopup(
        anchor: android.view.View, items: List<String>, method: String
    ): Boolean {
        val ctx = anchor.context ?: app() ?: return false
        return runCatching {
            val list = android.widget.ListView(ctx).apply {
                adapter = android.widget.ArrayAdapter(
                    ctx, android.R.layout.simple_list_item_1, ArrayList(items)
                )
                setBackgroundColor(android.graphics.Color.WHITE)
            }
            val popup = android.widget.PopupWindow(
                list,
                anchor.width.coerceAtLeast(320),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                true
            )
            popup.isOutsideTouchable = true
            list.setOnItemClickListener { _, _, position, _ ->
                invokeCb(
                    method,
                    arrayOf<Any?>(position, items.getOrNull(position) ?: "") to
                        arrayOf(Integer.TYPE, String::class.java),
                    arrayOf<Any?>(position) to arrayOf(Integer.TYPE),
                    emptyArray<Any?>() to emptyArray()
                )
                popup.dismiss()
            }
            popup.showAsDropDown(anchor)
            true
        }.getOrElse { cbFail("showListPopup", method, it); false }
    }

    // ===== 定时器(主线程,方法名回调,可取消) =====

    private val taskRegistry = java.util.concurrent.ConcurrentHashMap<Int, Runnable>()
    private val taskSeq = java.util.concurrent.atomic.AtomicInteger(1)

    /** 延时任务:delayMs 后在主线程回调 method(),返回任务 id。 */
    fun postDelayedTask(delayMs: Long, method: String): Int {
        val id = taskSeq.getAndIncrement()
        val task = Runnable {
            taskRegistry.remove(id)
            runCatching {
                PluginHost.invokePluginMethod(pluginId, method, emptyArray(), emptyArray())
            }.onFailure { cbFail("postDelayedTask", method, it) }
        }
        taskRegistry[id] = task
        mainHandler.postDelayed(task, delayMs.coerceAtLeast(0))
        return id
    }

    /** 周期任务:每 periodMs 在主线程回调 method(),直到 cancelTask。 */
    fun postIntervalTask(periodMs: Long, method: String): Int {
        val id = taskSeq.getAndIncrement()
        val period = periodMs.coerceAtLeast(50)
        lateinit var task: Runnable
        task = Runnable {
            if (!taskRegistry.containsKey(id)) return@Runnable
            runCatching {
                PluginHost.invokePluginMethod(pluginId, method, emptyArray(), emptyArray())
            }.onFailure { cbFail("postIntervalTask", method, it) }
            if (taskRegistry.containsKey(id)) {
                mainHandler.postDelayed(task, period)
            }
        }
        taskRegistry[id] = task
        mainHandler.postDelayed(task, period)
        return id
    }

    fun cancelTask(id: Int): Boolean {
        val task = taskRegistry.remove(id) ?: return false
        mainHandler.removeCallbacks(task)
        return true
    }

    fun cancelAllTasks(): Int {
        val all = taskRegistry.values.toList()
        taskRegistry.clear()
        all.forEach { mainHandler.removeCallbacks(it) }
        return all.size
    }

    fun getActiveTaskCount(): Int = taskRegistry.size

    /**
     * 宿主内部(非插件 API,不进 PRELUDE):插件卸载时由
     * PluginHost.doUnloadPlugin 在 onUnload 执行完后调用,统一回收
     * 本桥登记的资源——全部延时/周期任务、全部进度对话框、全部
     * 插件目录监听。三张登记表都是本桥实例字段,每插件一个桥实例,
     * 天然按插件隔离,只清自己的,不影响其它插件。
     */
    internal fun cleanupOnUnload() {
        runCatching { cancelAllTasks() }
        runCatching {
            progressDialogs.keys.toList().forEach { dismissProgressDialog(it) }
        }
        runCatching {
            watchRegistry.keys.toList().forEach { unwatchPluginDir(it) }
        }
        // 第十六批:聊天美化的解码位图内存缓存一并释放(磁盘成品保留)
        runCatching { WeChatChatTheme.clearMemory() }
    }

    /** 把插件方法投递到主线程执行一次。 */
    fun runOnUiThreadMethod(method: String): Boolean {
        mainHandler.post {
            runCatching {
                PluginHost.invokePluginMethod(pluginId, method, emptyArray(), emptyArray())
            }.onFailure { cbFail("runOnUiThreadMethod", method, it) }
        }
        return true
    }

    // ===== 插件间服务注册表 =====

    /** 把本插件的脚本方法 method 登记为服务 name,供其它插件 callService。 */
    fun registerService(name: String, method: String): Boolean =
        PluginHost.registerService(pluginId, name, method)

    fun unregisterService(name: String): Boolean =
        PluginHost.unregisterService(pluginId, name)

    fun hasService(targetPluginId: String, name: String): Boolean =
        PluginHost.serviceMethod(targetPluginId, name) != null

    fun getServiceNames(targetPluginId: String): List<String> =
        PluginHost.serviceNames(targetPluginId)

    /**
     * 调用目标插件登记的服务:以单个字符串参数调用其方法
     * method(argText),回退无参。返回是否调用成功。
     */
    fun callService(targetPluginId: String, name: String, argText: String): Boolean {
        val method = PluginHost.serviceMethod(targetPluginId, name) ?: return false
        val ok = runCatching {
            PluginHost.invokePluginMethod(
                targetPluginId, method,
                arrayOf(argText), arrayOf<Class<*>>(String::class.java)
            )
        }.getOrDefault(false)
        if (ok) return true
        return runCatching {
            PluginHost.invokePluginMethod(
                targetPluginId, method, emptyArray(), emptyArray()
            )
        }.getOrDefault(false)
    }

    // ===== 插件文件补缺 =====

    /** 插件目录内全部文件名(含子目录名,顶层一层,排序)。 */
    fun listPluginFiles(): List<String> = runCatching {
        pluginDir.listFiles()?.map { it.name }?.sorted() ?: emptyList()
    }.getOrDefault(emptyList())

    fun pluginFileExists(name: String): Boolean =
        pluginFile(name)?.exists() ?: false

    fun getPluginFileSize(name: String): Long =
        pluginFile(name)?.let { if (it.isFile) it.length() else -1 } ?: -1

    fun getPluginFileModified(name: String): Long =
        pluginFile(name)?.lastModified() ?: 0L

    fun deletePluginFile(name: String): Boolean {
        val f = pluginFile(name) ?: return false
        if (!f.isFile) return false
        return runCatching { f.delete() }.getOrDefault(false)
    }

    /** 插件目录总大小(递归,字节)。 */
    fun getPluginDirSizeBytes(): Long = runCatching {
        var total = 0L
        pluginDir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        total
    }.getOrDefault(-1L)

    // ===== 配置补缺 =====

    fun getConfigKeys(): List<String> = config.keys().sorted()

    fun getConfigMap(): Map<String, String> = config.snapshot()

    fun hasConfigKey(key: String): Boolean = config.keys().contains(key)

    fun removeConfigKey(key: String): Boolean {
        val removed = config.remove(key)
        if (removed) notifyConfigChanged(key)
        return removed
    }

    fun clearConfig(): Boolean {
        val oldKeys = config.keys()
        val ok = config.clearAll()
        if (ok) oldKeys.forEach { notifyConfigChanged(it) }
        return ok
    }

    // ===== 宿主日志 / 剪贴板历史直读 =====

    /** 宿主最近 count 条日志(Logger 内存滚动缓冲,旧→新)。 */
    fun getRecentHostLogs(count: Int): List<String> = Logger.recent(count)

    fun getHostLogCount(): Int = Logger.bufferedCount()

    /** 剪贴板历史(宿主监听留存,新→旧,最多 50 条)。 */
    fun getClipboardHistory(count: Int): List<String> =
        WeChatEventExt.clipboardHistory(count)

    fun clearClipboardHistory(): Boolean {
        WeChatEventExt.clearClipboardHistory()
        return true
    }

    // ===== 插件目录文件监听 =====

    private val watchRegistry =
        java.util.concurrent.ConcurrentHashMap<Int, android.os.FileObserver>()
    private val watchSeq = java.util.concurrent.atomic.AtomicInteger(1)

    /** 监听本插件目录文件变化:回调 method(fileName, eventMask),回退 (fileName)。返回监听 id。 */
    fun watchPluginDir(method: String): Int {
        val id = watchSeq.getAndIncrement()
        return runCatching {
            val observer = object : android.os.FileObserver(
                pluginDir.absolutePath, android.os.FileObserver.ALL_EVENTS
            ) {
                override fun onEvent(event: Int, path: String?) {
                    runCatching {
                        invokeCb(
                            method,
                            arrayOf<Any?>(path ?: "", event) to
                                arrayOf(String::class.java, Integer.TYPE),
                            arrayOf<Any?>(path ?: "") to arrayOf(String::class.java)
                        )
                    }.onFailure { cbFail("watchPluginDir", method, it) }
                }
            }
            observer.startWatching()
            watchRegistry[id] = observer
            id
        }.getOrElse { Logger.e("[$pluginId] watchPluginDir 失败", it); -1 }
    }

    fun unwatchPluginDir(id: Int): Boolean {
        val observer = watchRegistry.remove(id) ?: return false
        runCatching { observer.stopWatching() }
        return true
    }

    // ===== 反射补缺(类/静态字段/静态方法) =====

    private fun loadHostClass(className: String): Class<*>? = runCatching {
        Class.forName(className, false, hostLoader)
    }.getOrNull()

    /** 对象全部字段名(含父类,去重排序)。 */
    fun getObjectFieldNames(obj: Any?): List<String> {
        if (obj == null) return emptyList()
        val names = sortedSetOf<String>()
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            cls.declaredFields.forEach { names.add(it.name) }
            cls = cls.superclass
        }
        return names.toList()
    }

    /** 类的全部方法名(仅声明层,去重排序)。 */
    fun getClassMethodNames(className: String): List<String> {
        val cls = loadHostClass(className) ?: return emptyList()
        return runCatching {
            cls.declaredMethods.map { it.name }.distinct().sorted()
        }.getOrDefault(emptyList())
    }

    fun getStaticFieldValue(className: String, field: String): Any? {
        val cls = loadHostClass(className) ?: return null
        return runCatching {
            val f = cls.getDeclaredField(field)
            f.isAccessible = true
            f.get(null)
        }.getOrNull()
    }

    fun setStaticFieldValue(className: String, field: String, value: Any?): Boolean {
        val cls = loadHostClass(className) ?: return false
        return runCatching {
            val f = cls.getDeclaredField(field)
            f.isAccessible = true
            f.set(null, value)
            true
        }.getOrDefault(false)
    }

    /**
     * 按名调用静态方法:优先找单 String 参数版(传 argText),
     * 其次无参版。返回方法返回值(取不到为 null)。
     */
    fun invokeStaticMethodByName(
        className: String, method: String, argText: String
    ): Any? {
        val cls = loadHostClass(className) ?: return null
        return runCatching {
            val withArg = cls.declaredMethods.firstOrNull {
                it.name == method && java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            }
            if (withArg != null) {
                withArg.isAccessible = true
                return@runCatching withArg.invoke(null, argText)
            }
            val noArg = cls.declaredMethods.firstOrNull {
                it.name == method && java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.isEmpty()
            } ?: return@runCatching null
            noArg.isAccessible = true
            noArg.invoke(null)
        }.getOrNull()
    }

    fun getObjectClassName(obj: Any?): String = obj?.javaClass?.name ?: ""

    fun isObjectInstanceOf(obj: Any?, className: String): Boolean {
        if (obj == null) return false
        val cls = loadHostClass(className) ?: return false
        return cls.isInstance(obj)
    }

    fun getSuperclassName(className: String): String {
        val cls = loadHostClass(className) ?: return ""
        return cls.superclass?.name ?: ""
    }

    // ===== HTTP 补缺(JSON 直发 / 同步版) =====

    private fun rawHttpBlocking(
        method: String, url: String, bodyText: String?,
        contentType: String?, timeoutMs: Long
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            // 本函数的 timeoutMs 就是毫秒(第十四批新 API 的参数约定),
            // 不能过 normalizeTimeoutMs:那是给旧 get/post 的"秒/毫秒
            // 启发式"兜底,会把 500ms 放大成 500 秒
            val t = timeoutMs.coerceIn(1_000L, 600_000L).toInt()
            conn.connectTimeout = t
            conn.readTimeout = t
            conn.instanceFollowRedirects = true
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) WeBox")
            if (bodyText != null) {
                conn.doOutput = true
                if (contentType != null) conn.setRequestProperty("Content-Type", contentType)
                conn.outputStream.use { it.write(bodyText.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return stream?.use { readTextCapped(it, url) } ?: ""
        } finally {
            conn.disconnect()
        }
    }

    /** POST 一段 JSON 文本,响应经 method(body) 回调(异步,下载线程池)。 */
    fun httpPostJson(url: String, jsonText: String, method: String): Boolean {
        downloadPool.execute {
            val body = runCatching {
                rawHttpBlocking("POST", url, jsonText, "application/json; charset=UTF-8", 15_000)
            }.getOrElse {
                Logger.e("[$pluginId] httpPostJson 失败 url=$url", it)
                ""
            }
            mainHandler.post {
                runCatching {
                    invokeCb(
                        method,
                        arrayOf<Any?>(body) to arrayOf(String::class.java),
                        emptyArray<Any?>() to emptyArray()
                    )
                }.onFailure { cbFail("httpPostJson", method, it) }
            }
        }
        return true
    }

    /** 同步 GET(阻塞调用线程,别在主线程/回调里用;失败返空串)。 */
    fun httpGetBlocking(url: String, timeoutMs: Long): String = runCatching {
        rawHttpBlocking("GET", url, null, null, timeoutMs)
    }.getOrElse {
        Logger.e("[$pluginId] httpGetBlocking 失败 url=$url", it)
        ""
    }

    /** 同步 POST JSON(阻塞调用线程;失败返空串)。 */
    fun httpPostJsonBlocking(url: String, jsonText: String, timeoutMs: Long): String =
        runCatching {
            rawHttpBlocking("POST", url, jsonText, "application/json; charset=UTF-8", timeoutMs)
        }.getOrElse {
            Logger.e("[$pluginId] httpPostJsonBlocking 失败 url=$url", it)
            ""
        }

    // ===== 第十六批:聊天美化(气泡主题,core 委托 WeChatChatTheme) =====

    /** 本插件的主题缓存根目录(插件目录内,按插件隔离)。 */
    private fun chatThemeCacheRoot(): java.io.File =
        java.io.File(pluginDir, "theme_cache")

    /**
     * prepareChatTheme(themeDir):加载主题包。[themeDir] 是相对
     * 本插件目录的路径(经 pluginFile 越界校验)。首次加载解析
     * 并把成品落盘缓存,之后同主题/同微信版本/同 density 直接
     * 命中缓存。成功返 true。
     */
    fun prepareChatTheme(themeDir: String): Boolean {
        val dir = pluginFile(themeDir) ?: return false
        return WeChatChatTheme.prepare(dir, chatThemeCacheRoot())
    }

    /** 当前是否有已就绪的聊天主题。 */
    fun isChatThemeReady(): Boolean = WeChatChatTheme.isReady()

    /** 当前主题名(theme.prop 的 name,未就绪返空串)。 */
    fun getChatThemeName(): String = WeChatChatTheme.themeName()

    /** 最近一次 prepareChatTheme 是否命中了磁盘缓存(诊断用)。 */
    fun getChatThemeCacheHit(): Boolean = WeChatChatTheme.lastPrepareCacheHit

    /** 清掉本插件的主题磁盘缓存并卸下当前主题。 */
    fun clearChatThemeCache(): Boolean =
        WeChatChatTheme.clearCache(chatThemeCacheRoot())

    /** 在条目 View 里定位气泡背景 View(找不到返 null)。 */
    fun findChatBubbleView(itemView: Any?, bean: Any?): android.view.View? =
        WeChatChatTheme.findBubbleView(itemView, bean as? MsgInfoBean)

    /** 在条目 View 里定位气泡文字 TextView(找不到返 null)。 */
    fun findChatBubbleTextView(itemView: Any?, bean: Any?): android.view.View? =
        WeChatChatTheme.findBubbleTextView(itemView, bean as? MsgInfoBean)

    /** 条目左右:"self" 自己 / "peer" 对方 / "" 解不出。 */
    fun getChatItemSide(bean: Any?): String =
        WeChatChatTheme.sideOf(bean as? MsgInfoBean)

    /** 条目类型:text/image/voice/video/emoji/other/""。 */
    fun getChatItemKind(bean: Any?): String =
        WeChatChatTheme.kindOf(bean as? MsgInfoBean)

    /** 给一条消息上气泡主题(九宫格背景 + 字色 + 内边距)。 */
    fun applyChatBubbleTheme(itemView: Any?, bean: Any?): Boolean =
        WeChatChatTheme.applyBubble(itemView, bean as? MsgInfoBean)

    /** 从条目 View 上溯到聊天列表,把主题背景图设上去。 */
    fun applyChatBackgroundTheme(itemView: Any?): Boolean =
        WeChatChatTheme.applyBackground(itemView)

    /** 当前主题某侧的字色(0 = 主题没配,保持原色)。 */
    fun getChatThemeTextColor(isSelf: Boolean): Int =
        WeChatChatTheme.textColorOf(isSelf)
}
