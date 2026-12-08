// ============================================================
// 聊天气泡美化(WeBox 附带示例插件,第十六批)
//
// 二件套:聊天背景换图 + 气泡换九宫格图(左右各一)+ 跟随
// 字色。全部走宿主第十六批 API(WeChatChatTheme):
// - onLoad 里 prepareChatTheme("theme/default") 加载主题包:
//   首次加载宿主会解码、裁边、算拉伸区并把成品落盘缓存
//   (插件目录 theme_cache/),之后同主题/同微信版本/同
//   density 直接命中,不重复解析;
// - onBindChatItem 里每条消息 applyChatBubbleTheme 上气泡,
//   applyChatBackgroundTheme 上背景(宿主内有 tag 防重复,
//   滚动重绑定不会反复设背景/叠 padding)。
//
// 自适应:气泡图按 theme.prop 里写的拉伸区九宫格绘制——
// 四角固定、只拉中间,长短消息都撑得开不变形;没写拉伸区
// 时宿主默认取图中央 40%~60% 十字带。
//
// 边界:纯本地视图美化,对方看不到;不碰消息内容本身。
// 语法按原版 BeanShell 写(无 lambda)。
// ============================================================

boolean themeReady = false;
boolean themeErrorLogged = false;
int themeDiagCount = 0;

void onLoad() {
    String dir = getString("theme_dir", "theme/default");
    themeReady = prepareChatTheme(dir);
    if (themeReady) {
        log("ChatTheme: 主题已就绪 name=" + getChatThemeName()
            + " 缓存命中=" + getChatThemeCacheHit());
    } else {
        log("ChatTheme: 主题加载失败,检查插件目录下 " + dir + "/theme.prop 与图片是否齐全");
    }
}

void onBindChatItem(Object viewObj, Object bean) {
    if (!themeReady || viewObj == null || bean == null) return;
    try {
        applyChatBackgroundTheme(viewObj);
        boolean ok = applyChatBubbleTheme(viewObj, bean);
        if (themeDiagCount < 5) {
            themeDiagCount++;
            log("ChatTheme 诊断#" + themeDiagCount
                + ": kind=" + getChatItemKind(bean)
                + " side=" + getChatItemSide(bean)
                + " 气泡命中=" + ok);
        }
    } catch (Throwable t) {
        if (!themeErrorLogged) {
            themeErrorLogged = true;
            log("ChatTheme: 条目美化异常(只打一次): " + t);
        }
    }
}

void openSettings() {
    try {
        String dir = getString("theme_dir", "theme/default");
        boolean hit = getChatThemeCacheHit();
        toast("主题:" + getChatThemeName()
            + (themeReady ? "(已就绪" : "(未就绪")
            + (hit ? ",缓存命中)" : ")")
            + " 换主题改 config.prop 的 theme_dir 后重载插件");
    } catch (Throwable t) {
        log("ChatTheme: 设置面板异常: " + t);
    }
}
