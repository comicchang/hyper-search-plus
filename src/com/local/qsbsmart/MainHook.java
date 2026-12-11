package com.local.qsbsmart;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Field;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 小米全局搜索智能推荐与排序模块（作用域：com.android.quicksearchbox）：
 * 1. Hook RecentAppManager (com.android.quicksearchbox.recentapp.c):
 *    - 替换 g() 返回值：彻底绕过云端 getAppSuggest / 内置小游戏 JSON，改用本地多维推荐引擎。
 *    - 短路 h()/l() 与 F0.E0.a()/c()：彻底屏蔽推荐栏下载广告与小游戏插槽。
 * 2. Hook f3.d0.P()（可选）：屏蔽未读通知强行置顶，保持纯算法推荐顺序。
 * 3. Hook n2.i.N()（本地应用搜索排序）：
 *    - 强制 6 级硬匹配分层（完全 > 标题前缀 > 拼音/首字母前缀 > 词边界 > 标题子串 > 弱包含），
 *      同层内清零云端全网热度，改按本地推荐分 + 本地点击分排序。
 */
public class MainHook implements IXposedHookLoadPackage {

    public static final String TAG = "HyperSearchPlus";
    public static final String PKG_SELF = "com.local.qsbsmart";
    public static final String PKG_QSB = "com.android.quicksearchbox";

    public static final String ACTION_QUERY_STATE = "com.local.qsbsmart.ACTION_QUERY_STATE";
    public static final String ACTION_STATE_RESULT = "com.local.qsbsmart.ACTION_STATE_RESULT";
    public static final String ACTION_UPDATE_CONFIG = "com.local.qsbsmart.ACTION_UPDATE_CONFIG";
    public static final String ACTION_FORCE_SYNC = "com.local.qsbsmart.ACTION_FORCE_SYNC";
    public static final String ACTION_CLEAR_DATA = "com.local.qsbsmart.ACTION_CLEAR_DATA";

    private static final String PREF_NAME = "qsb_smart_rank_cfg";
    public static final String KEY_ENABLE_REC = "enable_smart_rec";
    public static final String KEY_BLOCK_ADS = "block_ads";
    public static final String KEY_ENABLE_RANK = "enable_smart_rank";
    public static final String KEY_BLOCK_NOTIFY_PIN = "block_notify_pin";
    public static final String KEY_ENABLE_GOOGLE_ENGINE = "enable_google_engine";
    public static final String KEY_ENABLE_GOOGLE_BROWSER = "enable_google_browser";
    public static final String KEY_BLOCK_H5_SUGGEST = "block_h5_suggest";
    public static final String KEY_W_RECENCY = "w_recency";
    public static final String KEY_W_FREQ = "w_freq";
    public static final String KEY_W_SLOT = "w_slot";
    public static final String KEY_W_LOC = "w_loc";
    public static final String KEY_BLACKLIST = "blacklist_pkgs";

    private static final Set<String> SYSTEM_EXCLUDED_PKGS = new HashSet<>(Arrays.asList(
            "android",
            "com.android.systemui",
            "com.miui.home",
            "com.android.quicksearchbox",
            "com.lbe.security.miui",
            "com.miui.packageinstaller",
            "com.android.permissioncontroller",
            "com.miui.securitycenter",
            "com.xiaomi.xmsf",
            "com.miui.guardprovider"
    ));

    private static volatile boolean sInitialized = false;
    private static Context sAppCtx;
    private static ContextCollector sCollector;
    private static Handler sWorker;

    // 推荐结果短期内存缓存（避免单次下拉 j()/k() 连续触发重复计算，同时供搜索排序复用）
    private static final Object sCacheLock = new Object();
    private static long sCacheTimeMs = 0L;
    private static List<SmartScoreEngine.RecScore> sCachedRecs = Collections.emptyList();
    private static Map<String, Double> sCachedRecScoreMap = Collections.emptyMap();

    // 最近搜索排序追踪日志（最多保留 12 条）
    private static final ArrayDeque<String> sRecentSearchTraces = new ArrayDeque<>();

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (!PKG_QSB.equals(lpparam.packageName) || !PKG_QSB.equals(lpparam.processName)) {
            return;
        }
        hookApplication(lpparam.classLoader);
        hookRecentAppAndAds(lpparam.classLoader);
        hookSearchRanking(lpparam.classLoader);
        GoogleSearchHook.install(lpparam);
    }

    static boolean isGoogleEngineEnabled() {
        return sAppCtx == null || getPrefs().getBoolean(KEY_ENABLE_GOOGLE_ENGINE, true);
    }

    static boolean isGoogleBrowserEnabled() {
        return sAppCtx == null || getPrefs().getBoolean(KEY_ENABLE_GOOGLE_BROWSER, true);
    }

    static boolean isBlockH5SuggestEnabled() {
        return sAppCtx == null || getPrefs().getBoolean(KEY_BLOCK_H5_SUGGEST, true);
    }

    private void hookApplication(final ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.quicksearchbox.QsbApplicationWrapper",
                    cl,
                    "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            initInQsbProcess((Context) param.thisObject);
                        }
                    });
            Log.i(TAG, "hooked QsbApplicationWrapper.onCreate");
        } catch (Throwable t) {
            Log.e(TAG, "hook QsbApplicationWrapper.onCreate failed", t);
            XposedBridge.log(t);
        }
    }

    private static synchronized void initInQsbProcess(Context app) {
        if (sInitialized || app == null) {
            return;
        }
        sInitialized = true;
        sAppCtx = app.getApplicationContext();
        sCollector = new ContextCollector(sAppCtx);

        HandlerThread ht = new HandlerThread("QsbSmartRankWorker");
        ht.start();
        sWorker = new Handler(ht.getLooper());

        // 启动时异步做一次初始同步
        sWorker.post(new Runnable() {
            @Override
            public void run() {
                refreshRecommendations(true);
            }
        });

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_QUERY_STATE);
        filter.addAction(ACTION_UPDATE_CONFIG);
        filter.addAction(ACTION_FORCE_SYNC);
        filter.addAction(ACTION_CLEAR_DATA);

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, final Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                final String action = intent.getAction();
                sWorker.post(new Runnable() {
                    @Override
                    public void run() {
                        if (ACTION_UPDATE_CONFIG.equals(action)) {
                            handleUpdateConfig(intent.getExtras());
                            refreshRecommendations(true);
                            replyState();
                        } else if (ACTION_FORCE_SYNC.equals(action)) {
                            refreshRecommendations(true);
                            replyState();
                        } else if (ACTION_CLEAR_DATA.equals(action)) {
                            if (sCollector != null) {
                                sCollector.clearAllEvents();
                            }
                            refreshRecommendations(true);
                            replyState();
                        } else if (ACTION_QUERY_STATE.equals(action)) {
                            refreshRecommendations(false);
                            replyState();
                        }
                    }
                });
            }
        };

        if (Build.VERSION.SDK_INT >= 33) {
            sAppCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            sAppCtx.registerReceiver(receiver, filter);
        }
        Log.i(TAG, "QsbSmartRank initialized in com.android.quicksearchbox");
    }

    private void hookRecentAppAndAds(final ClassLoader cl) {
        // 1. 替换推荐应用主列表源 RecentAppManager.g()
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.quicksearchbox.recentapp.c",
                    cl,
                    "g",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Context ctx = sAppCtx;
                            if (ctx == null) {
                                try {
                                    ctx = (Context) XposedHelpers.getObjectField(param.thisObject, "a");
                                } catch (Throwable ignored) {
                                }
                                if (ctx != null) initInQsbProcess(ctx);
                            }
                            if (sAppCtx == null || !getPrefs().getBoolean(KEY_ENABLE_REC, true)) {
                                return;
                            }
                            ArrayList<Object> smartList = buildSmartRecentAppObjects(cl);
                            if (smartList != null && !smartList.isEmpty()) {
                                param.setResult(smartList);
                            }
                        }
                    });
            Log.i(TAG, "hooked recentapp.c.g()");
        } catch (Throwable t) {
            Log.e(TAG, "hook recentapp.c.g() failed", t);
            XposedBridge.log(t);
        }

        // 2. 彻底关闭下载广告与小游戏推荐标志 recentapp.c.h() / recentapp.c.l()
        for (final String method : new String[]{"h", "l"}) {
            try {
                XposedHelpers.findAndHookMethod(
                        "com.android.quicksearchbox.recentapp.c",
                        cl,
                        method,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (sAppCtx != null && getPrefs().getBoolean(KEY_BLOCK_ADS, true)) {
                                    param.setResult(Boolean.FALSE);
                                }
                            }
                        });
            } catch (Throwable t) {
                Log.w(TAG, "hook recentapp.c." + method + " failed: " + t.getMessage());
            }
        }

        // 3. 拦截 F0.E0.a(LinkedList) 和 F0.E0.c(ArrayList, ArrayList) 广告插槽
        try {
            XposedHelpers.findAndHookMethod(
                    "F0.E0",
                    cl,
                    "a",
                    java.util.LinkedList.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (sAppCtx != null && getPrefs().getBoolean(KEY_BLOCK_ADS, true)) {
                                param.setResult(null);
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(
                    "F0.E0",
                    cl,
                    "c",
                    ArrayList.class,
                    ArrayList.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (sAppCtx != null && getPrefs().getBoolean(KEY_BLOCK_ADS, true)) {
                                param.setResult(null);
                            }
                        }
                    });
            Log.i(TAG, "hooked F0.E0 ad slots a()/c()");
        } catch (Throwable t) {
            Log.w(TAG, "hook F0.E0 ad slots failed: " + t.getMessage());
        }

        // 4. 可选：拦截未读通知强行置顶 f3.d0.P()
        try {
            XposedHelpers.findAndHookMethod(
                    "f3.d0",
                    cl,
                    "P",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (sAppCtx != null && getPrefs().getBoolean(KEY_BLOCK_NOTIFY_PIN, true)) {
                                param.setResult(Boolean.FALSE);
                            }
                        }
                    });
            Log.i(TAG, "hooked f3.d0.P() notify pin");
        } catch (Throwable t) {
            Log.w(TAG, "hook f3.d0.P() failed: " + t.getMessage());
        }
    }

    private void hookSearchRanking(final ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "n2.i",
                    cl,
                    "N",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (sAppCtx == null || !getPrefs().getBoolean(KEY_ENABLE_RANK, true)) {
                                return;
                            }
                            Object group = param.thisObject;
                            if (group == null) return;
                            boolean isLocalApp = false;
                            try {
                                Object res = XposedHelpers.callMethod(group, "y");
                                isLocalApp = Boolean.TRUE.equals(res);
                            } catch (Throwable ignored) {
                            }
                            if (!isLocalApp) {
                                return;
                            }
                            @SuppressWarnings("unchecked")
                            List<Object> items = (List<Object>) XposedHelpers.getObjectField(group, "s");
                            if (items == null || items.size() <= 1) {
                                return;
                            }
                            String query = safeGetString(group, "h");
                            if (TextUtils.isEmpty(query)) {
                                query = safeGetString(items.get(0), "c");
                            }
                            if (TextUtils.isEmpty(query)) {
                                return;
                            }
                            rerankLocalAppSuggestions(query, items);
                        }
                    });
            Log.i(TAG, "hooked n2.i.N() local app ranking");
        } catch (Throwable t) {
            Log.e(TAG, "hook n2.i.N() failed", t);
            XposedBridge.log(t);
        }
    }

    private static void rerankLocalAppSuggestions(String query, List<Object> items) {
        try {
            Map<String, Double> recMap = getRecScoreMapSnapshot();
            final Map<Object, Double> newScores = new HashMap<>(items.size());
            final Map<Object, SmartScoreEngine.RankResult> ranks = new HashMap<>(items.size());

            for (Object item : items) {
                if (item == null) continue;
                String pkg = safeGetString(item, "i");
                String title = safeGetString(item, "e");
                List<String> aliases = safeGetStringList(item, "s");
                String pinyin = safeGetString(item, "t");
                String splitPinyin = safeGetString(item, "u");
                String forShort = safeGetString(item, "v");
                List<String> aliasPinyin = safeGetStringList(item, "w");
                List<String> aliasForShort = safeGetStringList(item, "y");
                double origScore = safeGetDouble(item, "W");
                // 原厂 H = list[1] * localClickHotScore（当前系数 4.0），折算回原始本地点击热度
                double localHotRaw = Math.max(0.0, safeGetDouble(item, "H") / 4.0);

                double recNorm = 0.0;
                if (!TextUtils.isEmpty(pkg) && recMap.containsKey(pkg)) {
                    Double v = recMap.get(pkg);
                    if (v != null) recNorm = v;
                }

                SmartScoreEngine.AppCandidate cand = new SmartScoreEngine.AppCandidate(
                        pkg, title, aliases, pinyin, splitPinyin, forShort,
                        aliasPinyin, aliasForShort, origScore, localHotRaw);
                SmartScoreEngine.RankResult rr = SmartScoreEngine.computeSearchRank(query, cand, recNorm);

                safeSetDouble(item, "W", rr.finalScore);
                safeSetDouble(item, "J", rr.finalScore);
                newScores.put(item, rr.finalScore);
                ranks.put(item, rr);
            }

            Collections.sort(items, new Comparator<Object>() {
                @Override
                public int compare(Object a, Object b) {
                    double sa = newScores.containsKey(a) ? newScores.get(a) : 0.0;
                    double sb = newScores.containsKey(b) ? newScores.get(b) : 0.0;
                    return Double.compare(sb, sa);
                }
            });

            // 记录摘要追踪供 ConfigActivity 查看
            StringBuilder sb = new StringBuilder();
            String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            sb.append(ts).append(" q=\"").append(query).append("\" -> ");
            int limit = Math.min(5, items.size());
            for (int i = 0; i < limit; i++) {
                Object it = items.get(i);
                SmartScoreEngine.RankResult rr = ranks.get(it);
                if (i > 0) sb.append(" | ");
                sb.append('#').append(i + 1).append(' ').append(safeGetString(it, "e"));
                if (rr != null) {
                    sb.append('[').append(rr.tierLabel).append(' ')
                            .append(String.format(Locale.US, "%.0f", rr.finalScore)).append(']');
                }
            }
            String trace = sb.toString();
            synchronized (sRecentSearchTraces) {
                if (sRecentSearchTraces.size() >= 12) {
                    sRecentSearchTraces.removeFirst();
                }
                sRecentSearchTraces.addLast(trace);
            }
            Log.i(TAG, "[RANK] reranked " + items.size() + " local app items");
        } catch (Throwable t) {
            Log.e(TAG, "rerankLocalAppSuggestions error", t);
        }
    }

    private static ArrayList<Object> buildSmartRecentAppObjects(ClassLoader cl) {
        try {
            List<SmartScoreEngine.RecScore> scores = refreshRecommendations(false);
            if (scores.isEmpty()) {
                return null;
            }
            Class<?> recentAppCls = XposedHelpers.findClass("F0.d0", cl);
            PackageManager pm = sAppCtx.getPackageManager();
            ArrayList<Object> out = new ArrayList<>();

            // 生成 Top 32 候选，留足余量给原厂过滤 Dock 栏与用户手动隐藏列表
            for (SmartScoreEngine.RecScore sc : scores) {
                if (out.size() >= 32) break;
                Intent launch = pm.getLaunchIntentForPackage(sc.pkg);
                if (launch == null || launch.getComponent() == null) {
                    continue;
                }
                String label = resolveAppLabel(pm, sc.pkg);
                Object item = recentAppCls.getDeclaredConstructor().newInstance();
                safeSetObject(item, "g", sc.pkg);
                safeSetObject(item, "b", launch.getComponent().flattenToString());
                safeSetObject(item, "e", label);
                safeSetObject(item, "J", "LOCAL");
                safeSetBoolean(item, "I", true);
                out.add(item);
            }
            Log.i(TAG, "[REC] generated " + out.size() + " smart recent apps (loc="
                    + (sCollector != null ? sCollector.getCurrentLocationKey() : "") + ")");
            return out;
        } catch (Throwable t) {
            Log.e(TAG, "buildSmartRecentAppObjects failed", t);
            return null;
        }
    }

    private static List<SmartScoreEngine.RecScore> refreshRecommendations(boolean force) {
        long now = System.currentTimeMillis();
        synchronized (sCacheLock) {
            if (!force && !sCachedRecs.isEmpty() && (now - sCacheTimeMs) < 5000L) {
                return sCachedRecs;
            }
        }
        if (sCollector == null || sAppCtx == null) {
            return Collections.emptyList();
        }
        sCollector.syncIfNeeded(force);
        List<SmartScoreEngine.LaunchEvent> events = sCollector.loadRecentEvents();
        if (events.isEmpty()) {
            return Collections.emptyList();
        }

        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        boolean isWeekday = (dow != Calendar.SATURDAY && dow != Calendar.SUNDAY);
        String curLoc = sCollector.getCurrentLocationKey();

        Set<String> excluded = new HashSet<>(SYSTEM_EXCLUDED_PKGS);
        excluded.addAll(getUserBlacklist());

        SharedPreferences p = getPrefs();
        SmartScoreEngine.Weights w = new SmartScoreEngine.Weights(
                p.getInt(KEY_W_RECENCY, 35) / 100.0,
                p.getInt(KEY_W_FREQ, 20) / 100.0,
                p.getInt(KEY_W_SLOT, 25) / 100.0,
                p.getInt(KEY_W_LOC, 20) / 100.0
        );

        List<SmartScoreEngine.RecScore> computed = SmartScoreEngine.computeRecommendations(
                events, now, hour, isWeekday, curLoc, excluded, w);

        Map<String, Double> map = new HashMap<>(computed.size());
        for (SmartScoreEngine.RecScore rs : computed) {
            map.put(rs.pkg, rs.total);
        }
        synchronized (sCacheLock) {
            sCachedRecs = computed;
            sCachedRecScoreMap = map;
            sCacheTimeMs = now;
        }
        return computed;
    }

    private static Map<String, Double> getRecScoreMapSnapshot() {
        synchronized (sCacheLock) {
            if (!sCachedRecScoreMap.isEmpty()) {
                return sCachedRecScoreMap;
            }
        }
        refreshRecommendations(false);
        synchronized (sCacheLock) {
            return sCachedRecScoreMap;
        }
    }

    private static SharedPreferences getPrefs() {
        return sAppCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    private static Set<String> getUserBlacklist() {
        String raw = getPrefs().getString(KEY_BLACKLIST, "");
        Set<String> out = new HashSet<>();
        if (!TextUtils.isEmpty(raw)) {
            for (String s : raw.split("[,\\s\\n]+")) {
                String t = s.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out;
    }

    private static void handleUpdateConfig(Bundle extras) {
        if (extras == null || sAppCtx == null) return;
        SharedPreferences.Editor ed = getPrefs().edit();
        if (extras.containsKey(KEY_ENABLE_REC)) ed.putBoolean(KEY_ENABLE_REC, extras.getBoolean(KEY_ENABLE_REC, true));
        if (extras.containsKey(KEY_BLOCK_ADS)) ed.putBoolean(KEY_BLOCK_ADS, extras.getBoolean(KEY_BLOCK_ADS, true));
        if (extras.containsKey(KEY_ENABLE_RANK)) ed.putBoolean(KEY_ENABLE_RANK, extras.getBoolean(KEY_ENABLE_RANK, true));
        if (extras.containsKey(KEY_BLOCK_NOTIFY_PIN)) ed.putBoolean(KEY_BLOCK_NOTIFY_PIN, extras.getBoolean(KEY_BLOCK_NOTIFY_PIN, true));
        if (extras.containsKey(KEY_ENABLE_GOOGLE_ENGINE)) ed.putBoolean(KEY_ENABLE_GOOGLE_ENGINE, extras.getBoolean(KEY_ENABLE_GOOGLE_ENGINE, true));
        if (extras.containsKey(KEY_ENABLE_GOOGLE_BROWSER)) ed.putBoolean(KEY_ENABLE_GOOGLE_BROWSER, extras.getBoolean(KEY_ENABLE_GOOGLE_BROWSER, true));
        if (extras.containsKey(KEY_BLOCK_H5_SUGGEST)) ed.putBoolean(KEY_BLOCK_H5_SUGGEST, extras.getBoolean(KEY_BLOCK_H5_SUGGEST, true));
        if (extras.containsKey(KEY_W_RECENCY)) ed.putInt(KEY_W_RECENCY, clampWeight(extras.getInt(KEY_W_RECENCY, 35)));
        if (extras.containsKey(KEY_W_FREQ)) ed.putInt(KEY_W_FREQ, clampWeight(extras.getInt(KEY_W_FREQ, 20)));
        if (extras.containsKey(KEY_W_SLOT)) ed.putInt(KEY_W_SLOT, clampWeight(extras.getInt(KEY_W_SLOT, 25)));
        if (extras.containsKey(KEY_W_LOC)) ed.putInt(KEY_W_LOC, clampWeight(extras.getInt(KEY_W_LOC, 20)));
        if (extras.containsKey(KEY_BLACKLIST)) ed.putString(KEY_BLACKLIST, extras.getString(KEY_BLACKLIST, ""));
        ed.commit();
        Log.i(TAG, "config updated");
    }

    private static int clampWeight(int v) {
        return Math.max(0, Math.min(100, v));
    }

    private static void replyState() {
        if (sAppCtx == null) return;
        try {
            SharedPreferences p = getPrefs();
            Calendar cal = Calendar.getInstance();
            int hour = cal.get(Calendar.HOUR_OF_DAY);
            int dow = cal.get(Calendar.DAY_OF_WEEK);
            boolean weekday = (dow != Calendar.SATURDAY && dow != Calendar.SUNDAY);
            String curLoc = sCollector != null ? sCollector.getCurrentLocationKey() : "";

            List<SmartScoreEngine.RecScore> recs;
            synchronized (sCacheLock) {
                recs = new ArrayList<>(sCachedRecs);
            }

            PackageManager pm = sAppCtx.getPackageManager();
            StringBuilder recPreview = new StringBuilder();
            int shown = 0;
            for (SmartScoreEngine.RecScore rs : recs) {
                if (shown >= 12) break;
                if (pm.getLaunchIntentForPackage(rs.pkg) == null) continue;
                shown++;
                String label = resolveAppLabel(pm, rs.pkg);
                recPreview.append(String.format(Locale.US,
                        "%2d. %-10s %.2f [近%.2f 频%.2f 时%.2f 位%.2f | %d次]\n",
                        shown, truncate(label, 10), rs.total,
                        rs.recencyNorm, rs.freqNorm, rs.slotNorm, rs.locNorm, rs.launchCount));
            }
            if (shown == 0) {
                recPreview.append("(暂无本地事件，请确认已为全局搜索授予 UsageStats 权限)");
            }

            StringBuilder traceBuf = new StringBuilder();
            synchronized (sRecentSearchTraces) {
                for (String t : sRecentSearchTraces) {
                    traceBuf.append(t).append('\n');
                }
            }

            Intent resp = new Intent(ACTION_STATE_RESULT);
            resp.setPackage(PKG_SELF);
            resp.putExtra(KEY_ENABLE_REC, p.getBoolean(KEY_ENABLE_REC, true));
            resp.putExtra(KEY_BLOCK_ADS, p.getBoolean(KEY_BLOCK_ADS, true));
            resp.putExtra(KEY_ENABLE_RANK, p.getBoolean(KEY_ENABLE_RANK, true));
            resp.putExtra(KEY_BLOCK_NOTIFY_PIN, p.getBoolean(KEY_BLOCK_NOTIFY_PIN, true));
            resp.putExtra(KEY_ENABLE_GOOGLE_ENGINE, p.getBoolean(KEY_ENABLE_GOOGLE_ENGINE, true));
            resp.putExtra(KEY_ENABLE_GOOGLE_BROWSER, p.getBoolean(KEY_ENABLE_GOOGLE_BROWSER, true));
            resp.putExtra(KEY_BLOCK_H5_SUGGEST, p.getBoolean(KEY_BLOCK_H5_SUGGEST, true));
            resp.putExtra("google_blocked_count", GoogleSearchHook.getBlockedSuggestCount());
            resp.putExtra(KEY_W_RECENCY, p.getInt(KEY_W_RECENCY, 35));
            resp.putExtra(KEY_W_FREQ, p.getInt(KEY_W_FREQ, 20));
            resp.putExtra(KEY_W_SLOT, p.getInt(KEY_W_SLOT, 25));
            resp.putExtra(KEY_W_LOC, p.getInt(KEY_W_LOC, 20));
            resp.putExtra(KEY_BLACKLIST, p.getString(KEY_BLACKLIST, ""));
            resp.putExtra("usage_ok", sCollector != null && sCollector.isUsageStatsAvailable());
            resp.putExtra("total_events", sCollector != null ? sCollector.getTotalEvents() : 0);
            resp.putExtra("loc_events", sCollector != null ? sCollector.getLocTaggedEvents() : 0);
            resp.putExtra("cur_loc", TextUtils.isEmpty(curLoc) ? "(未识别/无网络或未授定位)" : curLoc);
            resp.putExtra("cur_time_slot", String.format(Locale.US, "%02d:00 (%s)", hour, weekday ? "工作日" : "周末"));
            resp.putExtra("rec_preview", recPreview.toString().trim());
            resp.putExtra("search_traces", traceBuf.length() > 0 ? traceBuf.toString().trim() : "(暂无搜索排序记录)");
            sAppCtx.sendBroadcast(resp);
        } catch (Throwable t) {
            Log.e(TAG, "replyState failed", t);
        }
    }

    private static String resolveAppLabel(PackageManager pm, String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(ai);
            if (!TextUtils.isEmpty(cs)) {
                return cs.toString();
            }
        } catch (Throwable ignored) {
        }
        return pkg;
    }

    private static String truncate(String s, int maxChars) {
        if (s == null) return "";
        return s.length() <= maxChars ? s : s.substring(0, maxChars - 1) + "…";
    }

    private static String safeGetString(Object obj, String field) {
        try {
            Object v = XposedHelpers.getObjectField(obj, field);
            return v != null ? String.valueOf(v) : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> safeGetStringList(Object obj, String field) {
        try {
            Object v = XposedHelpers.getObjectField(obj, field);
            if (v instanceof List) {
                return (List<String>) v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) throws NoSuchFieldException {
        Class<?> c = cls;
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static double safeGetDouble(Object obj, String field) {
        try {
            return findField(obj.getClass(), field).getDouble(obj);
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    private static void safeSetDouble(Object obj, String field, double val) {
        try {
            findField(obj.getClass(), field).setDouble(obj, val);
        } catch (Throwable ignored) {
        }
    }

    private static void safeSetObject(Object obj, String field, Object val) {
        try {
            findField(obj.getClass(), field).set(obj, val);
        } catch (Throwable ignored) {
        }
    }

    private static void safeSetBoolean(Object obj, String field, boolean val) {
        try {
            findField(obj.getClass(), field).setBoolean(obj, val);
        } catch (Throwable ignored) {
        }
    }
}
