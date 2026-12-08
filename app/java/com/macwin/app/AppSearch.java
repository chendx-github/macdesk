package com.macwin.app;

import android.os.Build;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.Map;

/**
 * 开始菜单的**拼音搜索**（零第三方依赖）。
 *
 * <p>做法：用系统自带的 ICU 音译器 {@code Han-Latin} 把中文名转成带声调拼音，再规范化成
 * 纯小写字母，从而支持三种输入：
 * <pre>
 *   全拼  "shezhi"  → 设置
 *   首字母 "sz"     → 设置 / 搜索 …
 *   子串  "yingyong"→ 应用市场
 * </pre>
 *
 * <p>{@code android.icu.text.Transliterator} 是 framework 自带（API 24+ 有类，Han-Latin 数据
 * 在 API 29+ 的 ICU 版本上才稳定），所以低于 29 时降级为「只匹配原名/包名」。
 * 结果按 label 缓存 —— 拼音转换是毫秒级的，但每次按键都重算没必要。
 */
final class AppSearch {

    private static final Map<String, String[]> CACHE =
            java.util.Collections.synchronizedMap(new HashMap<String, String[]>());

    private AppSearch() {
    }

    /** 返回 {全拼, 首字母}；取不到时返回 {小写原名, 小写原名}。 */
    private static String[] pinyinOf(String label) {
        if (label == null) return new String[]{"", ""};
        String[] hit = CACHE.get(label);
        if (hit != null) return hit;
        String full;
        String initials;
        String raw = label.toLowerCase(java.util.Locale.US);
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                android.icu.text.Transliterator t =
                        android.icu.text.Transliterator.getInstance("Han-Latin");
                // "设置" → "shè zhì"；去掉声调/空格 → "shezhi"，首字母 "sz"
                String latin = t.transliterate(label);
                full = stripMarks(latin);
                StringBuilder sb = new StringBuilder();
                for (String syl : latin.split("[^A-Za-z\\u00C0-\\u024F]+")) {
                    if (syl.isEmpty()) continue;
                    String s = stripMarks(syl);
                    if (!s.isEmpty()) sb.append(s.charAt(0));
                }
                initials = sb.length() > 0 ? sb.toString() : full;
            } catch (Throwable e) {
                full = raw;
                initials = raw;
            }
        } else {
            full = raw;
            initials = raw;
        }
        String[] out = new String[]{full, initials};
        CACHE.put(label, out);
        return out;
    }

    /** 去掉声调符号（NFD 后删掉组合字符）与非字母字符。 */
    private static String stripMarks(String s) {
        String d = Normalizer.normalize(s, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(d.length());
        for (int i = 0; i < d.length(); i++) {
            char ch = d.charAt(i);
            if (Character.getType(ch) == Character.NON_SPACING_MARK) continue;
            if (ch >= 'A' && ch <= 'Z') ch = (char) (ch + 32);
            if (ch >= 'a' && ch <= 'z') sb.append(ch);
        }
        return sb.toString();
    }

    /**
     * 查询匹配：原名子串 / 全拼前缀 / 首字母前缀 / 包名子串。
     * 多关键字用空格分隔（"she zhi" 也能命中）。
     */
    static boolean matches(AppCatalog.App app, String query) {
        if (query == null || query.trim().isEmpty()) return true;
        String label = app.label == null ? "" : app.label;
        String pkg = app.pkg == null ? "" : app.pkg;
        String lower = label.toLowerCase(java.util.Locale.US);
        String[] py = pinyinOf(label);
        for (String word : query.trim().toLowerCase(java.util.Locale.US).split("\\s+")) {
            if (word.isEmpty()) continue;
            boolean ok = lower.contains(word)
                    || py[0].contains(word)
                    || py[1].startsWith(word)
                    || pkg.toLowerCase(java.util.Locale.US).contains(word);
            if (!ok) return false;
        }
        return true;
    }

    /**
     * **预热**：在后台线程把所有 App 名字的拼音算好塞进缓存。
     *
     * <p>为什么必需：ICU 的 `Han-Latin` 音译器第一次调用要几十毫秒，75 个 App 全量要 1~3 秒。
     * 如果等到用户敲第一个字符才在主线程算，会直接卡住输入 → 系统弹 ANR（实测：
     * `dumpsys input` 里 FocusedWindows 变成 `Application Not Responding: com.macwin.app`，
     * 之后所有按键都进 ANR 对话框，搜索框只吃进第一个字符）。
     */
    static void prewarm(final java.util.List<AppCatalog.App> apps) {
        if (apps == null || apps.isEmpty()) return;
        // ★ 迭代**快照**：调用方（分身扫描 / 开始菜单刷新）可能在别的线程替换/追加列表，
        //   直接持有引用会在后台线程里撞 ConcurrentModificationException（实测直接把进程崩了：
        //   `FATAL EXCEPTION: appsearch-prewarm … ArrayList$Itr.checkForComodification`）。
        final java.util.List<AppCatalog.App> snapshot = new java.util.ArrayList<>(apps);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long t0 = android.os.SystemClock.elapsedRealtime();
                for (AppCatalog.App a : snapshot) {
                    try {
                        pinyinOf(a.label);
                    } catch (Throwable ignore) {
                    }
                }
                android.util.Log.i("MacDesk", "拼音预热完成 n=" + snapshot.size()
                        + " 耗时=" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
            }
        }, "appsearch-prewarm");
        t.setDaemon(true);
        t.start();
    }

    /** 调试/单测用：打印某个名字的拼音拆解。 */
    static String describe(String label) {
        String[] py = pinyinOf(label);
        return label + " -> full=" + py[0] + " initials=" + py[1];
    }
}