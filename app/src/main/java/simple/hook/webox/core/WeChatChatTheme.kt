package simple.hook.webox.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import me.hd.wauxv.data.bean.MsgInfoBean
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Properties

/**
 * 聊天气泡美化(第十六批,视图层本地美化):
 *
 * 给插件提供三件事——
 * 1. **气泡定位**:在 onBindChatItem 给的条目根 View 里定位气泡
 *    背景 View 与气泡文字 View。定位不碰头像:头像单元
 *    (ChattingAvatarImageView / MaskLayout)整支排除(第七批
 *    ChatTimeTag 的真机教训:绝不动头像 ImageView 本体,更不
 *    拆 MaskLayout)。文本消息按 bean 内容精确匹配 TextView;
 *    语音按时长文本形态匹配;图片取最大的一张非头像 ImageView。
 *    全部启发式都属「待真机验」:微信 8.0.80 聊天条目的气泡
 *    承载 View 没有宿主侧定位证据,首轮真机日志要核对命中率。
 * 2. **主题资源缓存**(仿 [DexCache] 的失效模型):
 *    - **key** = SHA-1(主题目录内全部文件的 相对路径+长度+
 *      修改时间 + 宿主指纹 [DexCache.hostFingerprint] +
 *      屏幕 density),主题包改一个字节、微信换版、密度变,
 *      key 都变,旧缓存自然够不着;
 *    - **磁盘层**:首次加载把主题图原样拷进缓存目录、把解析
 *      好的拉伸区/字色/内边距写成 meta.prop 落盘;下次
 *      prepare 时 meta 的 key 对上 = 命中,跳过解析与拷贝;
 *    - **内存层**:解码后的 Bitmap 进 [LruCache](按文件
 *      路径+修改时间键),RecyclerView 重绑定时每条消息都走
 *      apply,绝不能每条都 decodeFile——命中内存直接复用,
 *      Drawable 本身每条新建(轻量、只共享 Bitmap 与拉伸区)。
 * 3. **自适应九宫格**:气泡图按拉伸区切九块绘制(自研
 *    [NineSliceDrawable],不依赖 .9.png 标记边):四角固定
 *    尺寸、只拉中间行列,气泡随内容长短撑开不变形;内容
 *    内边距由主题配置给出,应用时以「条目原始 padding +
 *    主题内边距」写入,原始值按 View tag 保存,重绑定不叠加。
 *
 * 边界:纯视图层、纯本地——不碰网络、不读改消息内容本身,
 * 对方看到的仍是原样。全部 fail-soft:任何异常吞掉返回
 * false/null,绝不打断微信自己的条目绑定。
 */
object WeChatChatTheme {

    // 重绑定防叠加用的 tag key(与 ChatTimeTag 的 0x7E000021 错开)
    private const val TAG_ORIG_BG = 0x7E000031
    private const val TAG_ORIG_PADDING = 0x7E000032
    private const val TAG_ORIG_TEXTCOLOR = 0x7E000033
    private const val TAG_BG_APPLIED = 0x7E000034

    /** 解析后的主题包(进程内当前生效的一份)。 */
    private class ThemePack(
        val key: String,
        val name: String,
        val cacheDir: File,
        val bgName: String,
        val leftName: String,
        val rightName: String,
        val stretchLeft: Rect,
        val stretchRight: Rect,
        val padLeft: Rect,
        val padRight: Rect,
        val textLeft: Int,
        val textRight: Int
    )

    @Volatile
    private var current: ThemePack? = null

    /** 最近一次 prepare 是否命中磁盘缓存(诊断用)。 */
    @Volatile
    var lastPrepareCacheHit: Boolean = false
        private set

    /** 解码位图内存缓存:键 = 文件绝对路径 + 修改时间;上限 8 张(背景图大,气泡图小)。 */
    private val bitmapCache = LruCache<String, Bitmap>(8)

    // ================= 主题包准备 / 缓存 =================

    private fun densityNow(): Float =
        runCatching { DexResolver.hostApp()?.resources?.displayMetrics?.density }
            .getOrNull()?.takeIf { it > 0 } ?: 1f

    private fun hostVersionText(): String = runCatching {
        val app = DexResolver.hostApp() ?: return@runCatching "unknown"
        val pi = app.packageManager?.getPackageInfo("com.tencent.mm", 0)
            ?: return@runCatching "unknown"
        "${pi.versionName}#${pi.versionCode}"
    }.getOrElse { "unknown" }

    /**
     * 主题 key:主题内容指纹 + 宿主指纹 + density。
     * 任一变化都换 key(等价 DexCache 的指纹门,主题侧更细:
     * 连主题文件改一个字节都会失效)。
     */
    fun themeKeyOf(themeDir: File): String {
        val files = runCatching {
            themeDir.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(themeDir).path }
        }.getOrNull() ?: return ""
        if (files.none { it.name == "theme.prop" }) return ""
        val raw = buildString {
            for (f in files) {
                append(f.relativeTo(themeDir).path).append('#')
                append(f.length()).append('#').append(f.lastModified()).append(';')
            }
            append("host=").append(DexCache.hostFingerprint())
            append(";ver=").append(hostVersionText())
            append(";density=").append(densityNow())
        }
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun loadProps(file: File): Properties? = runCatching {
        if (!file.isFile) return null
        val props = Properties()
        // 必须走 Reader + UTF-8:Properties.load(InputStream) 按
        // ISO-8859-1 解码,中文主题名/配置会变乱码(rig driver 实证)
        FileInputStream(file).use { input ->
            java.io.InputStreamReader(input, Charsets.UTF_8).use { props.load(it) }
        }
        props
    }.getOrNull()

    /** 解析 "l,t,r,b" 四元组(像素);格式不对返 null。 */
    fun parseRectText(text: String?): Rect? {
        if (text.isNullOrBlank()) return null
        val parts = text.split(",").map { it.trim().toIntOrNull() ?: return null }
        if (parts.size != 4) return null
        return Rect(parts[0], parts[1], parts[2], parts[3])
    }

    /** 没写拉伸区时的默认区:图中央 40%~60% 的十字带(云朵类气泡的角都在四边,中央最安全)。 */
    fun defaultStretch(width: Int, height: Int): Rect = Rect(
        (width * 0.4f).toInt(), (height * 0.4f).toInt(),
        (width * 0.6f).toInt().coerceAtLeast((width * 0.4f).toInt() + 1),
        (height * 0.6f).toInt().coerceAtLeast((height * 0.4f).toInt() + 1)
    )

    private fun parseColor(text: String?, fallback: Int): Int {
        if (text.isNullOrBlank()) return fallback
        return runCatching { Color.parseColor(text.trim()) }.getOrDefault(fallback)
    }

    private fun rectToText(r: Rect): String = "${r.left},${r.top},${r.right},${r.bottom}"

    /**
     * 准备主题:解析 + 首次落盘 / 命中直接用。
     * [themeDir] 是主题包目录(含 theme.prop),[cacheRoot] 是
     * 调用方(桥层按插件隔离)给的缓存根目录。
     * 成功后 [current] 生效;失败保持旧主题不变并返回 false。
     */
    fun prepare(themeDir: File, cacheRoot: File): Boolean {
        lastPrepareCacheHit = false
        return runCatching {
            if (!themeDir.isDirectory) return false
            val key = themeKeyOf(themeDir)
            if (key.isEmpty()) return false
            val cacheDir = File(cacheRoot, key)
            val metaFile = File(cacheDir, "meta.prop")
            val meta = loadProps(metaFile)
            if (meta != null && meta.getProperty("key") == key) {
                // ---- 磁盘命中:成品都在缓存目录里,只读元数据 ----
                val pack = packFromProps(meta, cacheDir, key) ?: return false
                current = pack
                lastPrepareCacheHit = true
                Logger.i("WeChatChatTheme: 主题缓存命中 key=$key name=${pack.name}")
                return true
            }
            // ---- 首次加载:解析源主题、拷图、写元数据 ----
            val src = loadProps(File(themeDir, "theme.prop")) ?: return false
            cacheDir.mkdirs()
            val copied = Properties()
            copied.setProperty("key", key)
            copied.setProperty("name", src.getProperty("name", ""))
            copied.setProperty("density", densityNow().toString())
            for (slot in listOf("bg", "bubble_left", "bubble_right")) {
                val fileName = src.getProperty(
                    if (slot == "bg") "bg" else slot, ""
                )?.trim().orEmpty()
                if (fileName.isEmpty()) {
                    copied.setProperty(slot, "")
                    continue
                }
                val srcFile = File(themeDir, fileName)
                if (!srcFile.isFile) {
                    copied.setProperty(slot, "")
                    continue
                }
                val dstFile = File(cacheDir, fileName)
                srcFile.copyTo(dstFile, overwrite = true)
                copied.setProperty(slot, fileName)
            }
            // 拉伸区:配置写了就用配置;没写按图尺寸取默认中央区
            for ((slot, stretchKey) in listOf(
                "bubble_left" to "stretch_left", "bubble_right" to "stretch_right"
            )) {
                val configured = parseRectText(src.getProperty(stretchKey))
                val rect = configured ?: run {
                    val name = copied.getProperty(slot, "")
                    val bmp = if (name.isEmpty()) null else
                        BitmapFactory.decodeFile(File(cacheDir, name).absolutePath)
                    if (bmp != null) defaultStretch(bmp.width, bmp.height)
                    else Rect(0, 0, 1, 1)
                }
                copied.setProperty(stretchKey, rectToText(rect))
            }
            copied.setProperty(
                "pad_left",
                src.getProperty("pad_left", "12,8,12,8")?.trim() ?: "12,8,12,8"
            )
            copied.setProperty(
                "pad_right",
                src.getProperty("pad_right", "12,8,12,8")?.trim() ?: "12,8,12,8"
            )
            copied.setProperty("text_left", src.getProperty("text_left", "") ?: "")
            copied.setProperty("text_right", src.getProperty("text_right", "") ?: "")
            metaFile.outputStream().use { copied.store(it, "webox chat theme cache") }
            val pack = packFromProps(copied, cacheDir, key) ?: return false
            current = pack
            Logger.i("WeChatChatTheme: 主题首次加载完成 key=$key name=${pack.name} 缓存目录=$cacheDir")
            true
        }.getOrElse {
            Logger.e("WeChatChatTheme: prepare 失败", it)
            false
        }
    }

    private fun packFromProps(props: Properties, cacheDir: File, key: String): ThemePack? {
        val leftName = props.getProperty("bubble_left", "") ?: ""
        val rightName = props.getProperty("bubble_right", "") ?: ""
        if (leftName.isEmpty() && rightName.isEmpty()) return null
        val density = densityNow()
        fun dpRect(text: String?): Rect {
            val r = parseRectText(text) ?: Rect(12, 8, 12, 8)
            return Rect(
                Math.round(r.left * density), Math.round(r.top * density),
                Math.round(r.right * density), Math.round(r.bottom * density)
            )
        }
        return ThemePack(
            key = key,
            name = props.getProperty("name", "") ?: "",
            cacheDir = cacheDir,
            bgName = props.getProperty("bg", "") ?: "",
            leftName = leftName,
            rightName = rightName,
            stretchLeft = parseRectText(props.getProperty("stretch_left")) ?: Rect(0, 0, 1, 1),
            stretchRight = parseRectText(props.getProperty("stretch_right")) ?: Rect(0, 0, 1, 1),
            padLeft = dpRect(props.getProperty("pad_left")),
            padRight = dpRect(props.getProperty("pad_right")),
            textLeft = parseColor(props.getProperty("text_left"), 0),
            textRight = parseColor(props.getProperty("text_right"), 0)
        )
    }

    fun isReady(): Boolean = current != null

    fun themeName(): String = current?.name ?: ""

    /** 当前主题某侧的字色(0 = 主题没配,保持微信原色)。 */
    fun textColorOf(isSelf: Boolean): Int {
        val pack = current ?: return 0
        return if (isSelf) pack.textRight else pack.textLeft
    }

    /** 清磁盘 + 内存缓存(当前主题一并卸下)。 */
    fun clearCache(cacheRoot: File): Boolean {
        current = null
        bitmapCache.evictAll()
        return runCatching {
            if (cacheRoot.isDirectory) cacheRoot.deleteRecursively() else true
        }.getOrDefault(false)
    }

    /** 只清内存(插件卸载时调,磁盘成品保留给下次命中)。 */
    fun clearMemory() {
        bitmapCache.evictAll()
    }

    private fun obtainBitmap(file: File): Bitmap? {
        if (!file.isFile) return null
        val cacheKey = file.absolutePath + "#" + file.lastModified()
        bitmapCache.get(cacheKey)?.let { return it }
        val bmp = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            ?: return null
        bitmapCache.put(cacheKey, bmp)
        return bmp
    }

    // ================= 九宫格自适应 Drawable =================

    /**
     * 九宫格 Drawable:按 [stretch] 切九块,四角原尺寸、
     * 中间行列拉伸。目标尺寸小于四角总和时角按比例收缩,
     * 中间块归零,不画出负尺寸。Bitmap 共享、Drawable 每条
     * 消息新建,重绑定成本只有九次 drawBitmap。
     */
    class NineSliceDrawable(
        private val bitmap: Bitmap,
        private val stretch: Rect
    ) : Drawable() {
        private val paint = Paint()
        private val srcRect = Rect()
        private val dstRect = Rect()

        override fun getIntrinsicWidth(): Int = bitmap.width
        override fun getIntrinsicHeight(): Int = bitmap.height

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}

        override fun getOpacity(): Int = -3 // PixelFormat.TRANSLUCENT

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty || bitmap.width <= 0 || bitmap.height <= 0) return
            val sl = stretch.left.coerceIn(0, bitmap.width - 1)
            val sr = stretch.right.coerceIn(sl + 1, bitmap.width)
            val st = stretch.top.coerceIn(0, bitmap.height - 1)
            val sb = stretch.bottom.coerceIn(st + 1, bitmap.height)
            val fixedW = sl + (bitmap.width - sr)
            val fixedH = st + (bitmap.height - sb)
            // 目标太小时四角等比收缩
            val scaleX = if (fixedW > 0 && b.width() < fixedW) b.width().toFloat() / fixedW else 1f
            val scaleY = if (fixedH > 0 && b.height() < fixedH) b.height().toFloat() / fixedH else 1f
            val dl = Math.round(sl * scaleX)
            val dr = b.width() - Math.round((bitmap.width - sr) * scaleX)
            val dt = Math.round(st * scaleY)
            val db = b.height() - Math.round((bitmap.height - sb) * scaleY)
            val srcX = intArrayOf(0, sl, sr, bitmap.width)
            val srcY = intArrayOf(0, st, sb, bitmap.height)
            val dstX = intArrayOf(b.left, b.left + dl, b.left + dr, b.right)
            val dstY = intArrayOf(b.top, b.top + dt, b.top + db, b.bottom)
            for (row in 0..2) {
                for (col in 0..2) {
                    if (srcX[col + 1] <= srcX[col] || srcY[row + 1] <= srcY[row]) continue
                    if (dstX[col + 1] <= dstX[col] || dstY[row + 1] <= dstY[row]) continue
                    srcRect.set(srcX[col], srcY[row], srcX[col + 1], srcY[row + 1])
                    dstRect.set(dstX[col], dstY[row], dstX[col + 1], dstY[row + 1])
                    canvas.drawBitmap(bitmap, srcRect, dstRect, paint)
                }
            }
        }
    }

    // ================= 气泡定位 =================

    private fun collectTextViews(v: View, out: ArrayList<TextView>) {
        if (v is TextView) out.add(v)
        val g = v as? ViewGroup ?: return
        for (i in 0 until g.childCount) {
            g.getChildAt(i)?.let { collectTextViews(it, out) }
        }
    }

    private fun isAvatarView(v: View): Boolean {
        var cur: View? = v
        while (cur != null) {
            val name = cur.javaClass.name
            if (name.contains("ChattingAvatarImageView") || name.contains("MaskLayout")) return true
            cur = cur.parent as? View
        }
        return false
    }

    private val voiceTextPattern = Regex("^\\d{1,3}\\s*[\"″秒']+$")
    private val timeTextPattern = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")

    /**
     * 定位气泡文字 View:
     * - 文本消息:与 bean 内容全等的那支 TextView(同文重复时取第一支);
     * - 语音消息:时长形态(如 12″)的 TextView;
     * - 其他类型:带背景的 TextView 里最大的一支,都没有返 null。
     * 头像子树整支排除。
     */
    fun findBubbleTextView(itemView: Any?, bean: MsgInfoBean?): TextView? {
        val root = itemView as? View ?: return null
        val texts = ArrayList<TextView>()
        collectTextViews(root, texts)
        val usable = texts.filterNot { isAvatarView(it) }
        if (usable.isEmpty()) return null
        if (bean != null && bean.isText()) {
            val content = runCatching { bean.getContent() }.getOrDefault("").trim()
            if (content.isNotEmpty()) {
                usable.firstOrNull { it.text?.toString()?.trim() == content }?.let { return it }
                usable.firstOrNull {
                    it.text?.toString()?.contains(content) == true
                }?.let { return it }
            }
        }
        if (bean != null && bean.isVoice()) {
            usable.firstOrNull {
                voiceTextPattern.matches(it.text?.toString()?.trim() ?: "")
            }?.let { return it }
        }
        return usable.filterNot {
            timeTextPattern.matches(it.text?.toString()?.trim() ?: "")
        }.maxByOrNull { it.width * it.height }
            ?: usable.maxByOrNull { it.width * it.height }
    }

    /**
     * 定位气泡背景 View:
     * - 文本/语音:从文字 View 沿 parent 上溯(最多 4 层),取
     *   第一支带背景的;都没有就用文字 View 本身(微信文本
     *   气泡多半就是 TextView 自带背景);
     * - 图片:条目里最大的一支非头像 ImageView(头像是
     *   24~64dp 见方,图片消息尺寸/比例都不同);
     * - 其他类型返 null,插件跳过即可。
     * 绝不返回条目根 View 本身(防把整行涂了)。
     */
    fun findBubbleView(itemView: Any?, bean: MsgInfoBean?): View? {
        val root = itemView as? View ?: return null
        if (bean != null && bean.isImage()) {
            return findContentImage(root)
        }
        val tv = findBubbleTextView(root, bean) ?: return null
        var cur: View = tv
        var depth = 0
        while (depth < 4) {
            if (cur !== root && cur.background != null) return cur
            cur = cur.parent as? View ?: break
            depth++
        }
        return tv
    }

    private fun findContentImage(root: View): ImageView? {
        var best: ImageView? = null
        var bestArea = -1
        fun walk(v: View) {
            if (v is ImageView && !isAvatarView(v)) {
                val area = v.width * v.height
                // 头像尺寸带(24~64dp 见方)再排一次,防类名变了漏网
                val density = densityNow()
                val avatarSized = v.width in (24 * density).toInt()..(64 * density).toInt() &&
                    v.height in (24 * density).toInt()..(64 * density).toInt() &&
                    Math.abs(v.width - v.height) <= (4 * density).toInt()
                if (!avatarSized && area > bestArea) {
                    best = v
                    bestArea = area
                }
            }
            val g = v as? ViewGroup ?: return
            for (i in 0 until g.childCount) g.getChildAt(i)?.let { walk(it) }
        }
        walk(root)
        return best
    }

    /** 条目左右:self = 自己发的(右侧),peer = 对方(左侧)。 */
    fun sideOf(bean: MsgInfoBean?): String = when {
        bean == null -> ""
        runCatching { bean.isSend() }.getOrDefault(false) -> "self"
        else -> "peer"
    }

    /** 条目类型:text / image / voice / video / emoji / other。 */
    fun kindOf(bean: MsgInfoBean?): String = when {
        bean == null -> ""
        runCatching { bean.isText() }.getOrDefault(false) -> "text"
        runCatching { bean.isImage() }.getOrDefault(false) -> "image"
        runCatching { bean.isVoice() }.getOrDefault(false) -> "voice"
        runCatching { bean.isVideo() }.getOrDefault(false) -> "video"
        runCatching { bean.isEmoji() }.getOrDefault(false) -> "emoji"
        else -> "other"
    }

    // ================= 应用 =================

    private fun rememberOriginals(target: View, textView: TextView?) {
        if (runCatching { target.getTag(TAG_ORIG_BG) }.getOrNull() == null) {
            runCatching { target.setTag(TAG_ORIG_BG, target.background ?: "") }
            runCatching {
                target.setTag(
                    TAG_ORIG_PADDING,
                    intArrayOf(
                        target.paddingLeft, target.paddingTop,
                        target.paddingRight, target.paddingBottom
                    )
                )
            }
        }
        if (textView != null &&
            runCatching { textView.getTag(TAG_ORIG_TEXTCOLOR) }.getOrNull() == null
        ) {
            runCatching { textView.setTag(TAG_ORIG_TEXTCOLOR, textView.currentTextColor) }
        }
    }

    /**
     * 给一条消息上气泡主题:换九宫格背景 + 主题字色 +
     * padding(原始 + 主题内边距,tag 保存原始值防重绑定叠加)。
     * 图片消息只换承载 ImageView 的背景框,语音/文本同路。
     */
    fun applyBubble(itemView: Any?, bean: MsgInfoBean?): Boolean {
        val pack = current ?: return false
        val root = itemView as? View ?: return false
        return runCatching {
            val isSelf = sideOf(bean) == "self"
            val bmpName = if (isSelf) pack.rightName else pack.leftName
            if (bmpName.isEmpty()) return false
            val bmp = obtainBitmap(File(pack.cacheDir, bmpName)) ?: return false
            val target = findBubbleView(root, bean) ?: return false
            val textView = findBubbleTextView(root, bean)
            rememberOriginals(target, textView)
            val basePad = runCatching {
                target.getTag(TAG_ORIG_PADDING) as? IntArray
            }.getOrNull() ?: intArrayOf(
                target.paddingLeft, target.paddingTop, target.paddingRight, target.paddingBottom
            )
            val pad = if (isSelf) pack.padRight else pack.padLeft
            target.background = NineSliceDrawable(
                bmp, if (isSelf) pack.stretchRight else pack.stretchLeft
            )
            // 图片消息不改 padding(图本身就是内容,内边距会挤图)
            if (bean == null || !bean.isImage()) {
                target.setPadding(
                    basePad[0] + pad.left, basePad[1] + pad.top,
                    basePad[2] + pad.right, basePad[3] + pad.bottom
                )
            }
            val color = textColorOf(isSelf)
            if (color != 0 && textView != null) textView.setTextColor(color)
            true
        }.getOrElse {
            Logger.w("WeChatChatTheme: applyBubble 失败: $it")
            false
        }
    }

    /**
     * 给聊天页换背景图:从条目 View 沿 parent 上溯找到列表
     * 容器( AbsListView / RecyclerView ),把主题 bg 设上去。
     * 同一列表只设一次(tag 标记),滚动重绑定不反复 set。
     */
    fun applyBackground(itemView: Any?): Boolean {
        val pack = current ?: return false
        if (pack.bgName.isEmpty()) return false
        val root = itemView as? View ?: return false
        return runCatching {
            var cur: View? = root
            var list: View? = null
            while (cur != null) {
                if (isListContainer(cur)) {
                    list = cur
                    break
                }
                cur = cur.parent as? View
            }
            val target = list ?: return false
            val appliedKey = runCatching { target.getTag(TAG_BG_APPLIED) as? String }.getOrNull()
            if (appliedKey == pack.key) return true
            val bmp = obtainBitmap(File(pack.cacheDir, pack.bgName)) ?: return false
            target.background = BitmapDrawable(target.resources, bmp)
            runCatching { target.setTag(TAG_BG_APPLIED, pack.key) }
            true
        }.getOrElse {
            Logger.w("WeChatChatTheme: applyBackground 失败: $it")
            false
        }
    }

    private fun isListContainer(view: View): Boolean {
        if (view is android.widget.AbsListView) return true
        var cls: Class<*>? = view.javaClass
        while (cls != null) {
            if (cls.name == "androidx.recyclerview.widget.RecyclerView") return true
            cls = cls.superclass
        }
        return false
    }
}
