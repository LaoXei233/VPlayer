package com.vplayer.client.media;

import java.util.Locale;
import java.util.Set;

/** 视频地址的整理与安全检查。 */
public final class MediaUrl {

    /** 允许的网络协议。地址由服务器转发给附近所有玩家，不能让人借此使用 FFmpeg 的特殊协议。 */
    private static final Set<String> SCHEMES = Set.of("http", "https", "rtsp", "rtsps", "rtmp", "rtmps");
    /** 会在本机打开监听端口的协议，只允许玩家自己输入。 */
    private static final Set<String> OWN_SCHEMES = Set.of("rtp", "udp", "tcp");

    /** 去掉复制粘贴带来的多余字符：BOM、首尾空白、Windows"复制文件地址"自带的引号、file:// 前缀。 */
    public static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace("\uFEFF", "").replace("\n", "").replace("\r", "").trim();
        while (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.regionMatches(true, 0, "file:///", 0, 8)) {
            s = s.substring(8);
        }
        return s;
    }

    /**
     * 检查地址能不能播放，返回语言文件里的错误键；没问题返回 null。
     *
     * @param trusted 地址一定是玩家自己输入的（没有对外开放的单人世界）
     */
    public static String problem(String url, boolean trusted) {
        // 只认两种写法："盘符:路径 / 普通路径" 和 "允许的协议://…"。
        // 其它带冒号的一律拒绝：FFmpeg 有 subfile,…: 这类不带 :// 的特殊协议，能绕过下面的路径检查。
        int colon = url.indexOf(':');
        if (colon > 1) {
            String scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
            return url.startsWith("://", colon) && (SCHEMES.contains(scheme) || trusted && OWN_SCHEMES.contains(scheme))
                    ? null : "screen.vplayer.error.scheme";
        }
        // 网络共享路径（\\主机\…、\??\UNC\… 等写法）会让 Windows 自动向对方发送登录凭据：
        // 别人发来的本地路径只允许"盘符:\"开头
        if (!trusted && !(colon == 1 && Character.isLetter(url.charAt(0)) && url.length() > 3
                && (url.charAt(2) == '\\' || url.charAt(2) == '/'))) {
            return "screen.vplayer.error.unc";
        }
        return null;
    }

    private MediaUrl() {}
}