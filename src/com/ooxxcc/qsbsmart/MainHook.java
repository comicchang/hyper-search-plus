package com.ooxxcc.qsbsmart;

import android.content.BroadcastReceiver;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 小米全局搜索智能推荐与排序模块（作用域：com.android.quicksearchbox）：
 * 1. 控制广播受 signature 权限保护，配置一律经 UID 鉴权的 UsageStatsProvider 拉取；
 * 2. 所有 UsageStats / SQLite / PackageManager 预解析全部收口到串行后台工作线程，
 *    主线程 Hook 仅 O(1) 读取不可变 RecSnapshot，杜绝主线程卡顿与并发覆盖；
 * 3. 搜索重排采用 6 级硬匹配分层且彻底清零原厂云端分，避免二次重排污染。
 */
public class MainHook implements IXposedHookLoadPackage {

    public static final String TAG = "HyperSearchPlus";
    public static final String PKG_SELF = "com.ooxxcc.qsbsmart";
    public static final String PKG_QSB = "com.android.quicksearchbox";
    public static final String PERM_CONTROL = "com.ooxxcc.qsbsmart.permission.CONTROL";

    public static final String ACTION_QUERY_STATE = "com.ooxxcc.qsbsmart.ACTION_QUERY_STATE";
    public static final String ACTION_STATE_RESULT = "com.ooxxcc.qsbsmart.ACTION_STATE_RESULT";
    public static final String ACTION_UPDATE_CONFIG = "com.ooxxcc.qsbsmart.ACTION_UPDATE_CONFIG";
    public static final String ACTION_FORCE_SYNC = "com.ooxxcc.qsbsmart.ACTION_FORCE_SYNC";
    public static final String ACTION_CLEAR_DATA = "com.ooxxcc.qsbsmart.ACTION_CLEAR_DATA";
    public static final String EXTRA_QUERY_NONCE = "query_nonce";
    public static final String EXTRA_SAVE_ACK = "save_ack";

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

    private static final long SNAPSHOT_TTL_MS = 5000L;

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

    private static final class AppMeta {
        final String pkg;
        final String componentFlatten;
        final String label;

        AppMeta(String pkg, String componentFlatten, String label) {
            this.pkg = pkg;
            this.componentFlatten = componentFlatten;
            this.label = label;
        }
    }

    private static final class RecSnapshot {
        final List<SmartScoreEngine.RecScore> recs;
        final Map<String, Double> scoreMap;
        final List<AppMeta> readyApps;
        final long computedAtMs;
        final String locKey;

        RecSnapshot(List<SmartScoreEngine.RecScore> recs,
                    Map<String, Double> scoreMap,
                    List<AppMeta> readyApps,
                    long computedAtMs,
                    String locKey) {
            this.recs = recs;
            this.scoreMap = scoreMap;
            this.readyApps = readyApps;
            this.computedAtMs = computedAtMs;
            this.locKey = locKey;
        }

        static final RecSnapshot EMPTY = new RecSnapshot(
                Collections.<SmartScoreEngine.RecScore>emptyList(),
                Collections.<String, Double>emptyMap(),
                Collections.<AppMeta>emptyList(),
                0L,
                "");
    }

    private static volatile boolean sInitialized = false;
    private static volatile Context sAppCtx;
    private static volatile ContextCollector sCollector;
    private static volatile Handler sWorker;

    // 单写者（sWorker）不可变快照，Hook 热路径零锁零 I/O 直接读取
    private static volatile RecSnapshot sSnapshot = RecSnapshot.EMPTY;
    private static final AtomicBoolean sRefreshScheduled = new AtomicBoolean(false);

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

        // 启动时在后台串行同步配置与初始推荐快照
        sWorker.post(new Runnable() {
            @Override
            public void run() {
                pullAuthoritativeConfig();
                refreshRecommendationsOnWorker(true);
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
                final String nonce = intent.getStringExtra(EXTRA_QUERY_NONCE);
                sWorker.post(new Runnable() {
                    @Override
                    public void run() {
                        if (ACTION_UPDATE_CONFIG.equals(action)) {
                            // 仅将广播作为无负载触发信号，权威配置一律经 UID 鉴权 Provider 拉取
                            boolean pulled = pullAuthoritativeConfig();
                            refreshRecommendationsOnWorker(true);
                            replyState(nonce, pulled);
                        } else if (ACTION_FORCE_SYNC.equals(action)) {
                            refreshRecommendationsOnWorker(true);
                            replyState(nonce, false);
                        } else if (ACTION_CLEAR_DATA.equals(action)) {
                            if (sCollector != null) {
                                sCollector.clearAllEvents();
                            }
                            refreshRecommendationsOnWorker(true);
                            replyState(nonce, false);
                        } else if (ACTION_QUERY_STATE.equals(action)) {
                            pullAuthoritativeConfig();
                            refreshRecommendationsOnWorker(false);
                            replyState(nonce, false);
                        }
                    }
                });
            }
        };

        // 限制发送者必须持有本模块自签 signature 权限 PERM_CONTROL，阻断第三方应用伪造控制广播
        if (Build.VERSION.SDK_INT >= 33) {
            sAppCtx.registerReceiver(receiver, filter, PERM_CONTROL, null, Context.RECEIVER_EXPORTED);
        } else {
            sAppCtx.registerReceiver(receiver, filter, PERM_CONTROL, null);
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
            Log.i(TAG, "hooked F0.E0.a()");
        } catch (Throwable t) {
            Log.w(TAG, "hook F0.E0.a() failed: " + t.getMessage());
        }
        try {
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
            Log.i(TAG, "hooked F0.E0.c()");
        } catch (Throwable t) {
            Log.w(TAG, "hook F0.E0.c() failed: " + t.getMessage());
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
            int writeFailures = 0;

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
                double localHotRaw = Math.max(0.0, safeGetDouble(item, "H") / 4.0);

                double recNorm = 0.0;
                if (!TextUtils.isEmpty(pkg) && recMap.containsKey(pkg)) {
                    Double v = recMap.get(pkg);
                    if (v != null) recNorm = v;
                }

                SmartScoreEngine.AppCandidate cand = new SmartScoreEngine.AppCandidate(
                        pkg, title, aliases, pinyin, splitPinyin, forShort,
                        aliasPinyin, aliasForShort, 0.0, localHotRaw);
                SmartScoreEngine.RankResult rr = SmartScoreEngine.computeSearchRank(query, cand, recNorm);

                if (!safeSetDouble(item, "W", rr.finalScore)) writeFailures++;
                if (!safeSetDouble(item, "J", rr.finalScore)) writeFailures++;
                newScores.put(item, rr.finalScore);
                ranks.put(item, rr);
            }

            try {
                Collections.sort(items, new Comparator<Object>() {
                    @Override
                    public int compare(Object a, Object b) {
                        double sa = newScores.containsKey(a) ? newScores.get(a) : 0.0;
                        double sb = newScores.containsKey(b) ? newScores.get(b) : 0.0;
                        return Double.compare(sb, sa);
                    }
                });
            } catch (UnsupportedOperationException uoe) {
                Log.w(TAG, "rerankLocalAppSuggestions: host list is unmodifiable");
                return;
            }

            if (writeFailures > 0) {
                Log.w(TAG, "rerankLocalAppSuggestions: score field write failures=" + writeFailures);
            }

            // 记录摘要追踪供 ConfigActivity 查看（使用 Calendar 避免 SimpleDateFormat 分配）
            Calendar nowCal = Calendar.getInstance();
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.US, "%02d:%02d:%02d",
                    nowCal.get(Calendar.HOUR_OF_DAY),
                    nowCal.get(Calendar.MINUTE),
                    nowCal.get(Calendar.SECOND)));
            sb.append(" q=\"").append(query).append("\" -> ");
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

    /**
     * 主线程零 I/O 构建推荐对象：只读取后台工作线程预计算好的 RecSnapshot；
     * 若快照过期则异步触发后台刷新，若关键反射字段写入失败则整批回退原厂，绝不产出残缺对象。
     */
    private static ArrayList<Object> buildSmartRecentAppObjects(ClassLoader cl) {
        try {
            RecSnapshot snap = getSnapshotAndMaybeRefresh();
            if (snap.readyApps.isEmpty()) {
                return null;
            }
            Class<?> recentAppCls = XposedHelpers.findClass("F0.d0", cl);
            ArrayList<Object> out = new ArrayList<>(snap.readyApps.size());

            for (AppMeta meta : snap.readyApps) {
                Object item = recentAppCls.getDeclaredConstructor().newInstance();
                boolean okPkg = safeSetObject(item, "g", meta.pkg);
                boolean okComp = safeSetObject(item, "b", meta.componentFlatten);
                boolean okLabel = safeSetObject(item, "e", meta.label);
                boolean okSrc = safeSetObject(item, "J", "LOCAL");
                boolean okFlag = safeSetBoolean(item, "I", true);
                if (!okPkg || !okComp || !okLabel || !okSrc || !okFlag) {
                    Log.w(TAG, "[REC] F0.d0 field schema mismatch (pkg=" + okPkg + ", comp=" + okComp
                            + ", label=" + okLabel + "), falling back to stock");
                    return null;
                }
                out.add(item);
            }
            Log.i(TAG, "[REC] generated " + out.size() + " smart recent apps (loc=" + snap.locKey + ")");
            return out;
        } catch (Throwable t) {
            Log.e(TAG, "buildSmartRecentAppObjects failed", t);
            return null;
        }
    }

    private static RecSnapshot getSnapshotAndMaybeRefresh() {
        RecSnapshot snap = sSnapshot;
        long now = System.currentTimeMillis();
        if ((now - snap.computedAtMs) >= SNAPSHOT_TTL_MS) {
            scheduleAsyncRefresh();
        }
        return snap;
    }

    private static void scheduleAsyncRefresh() {
        Handler worker = sWorker;
        if (worker == null) return;
        if (!sRefreshScheduled.compareAndSet(false, true)) {
            return;
        }
        worker.post(new Runnable() {
            @Override
            public void run() {
                try {
                    refreshRecommendationsOnWorker(false);
                } finally {
                    sRefreshScheduled.set(false);
                }
            }
        });
    }

    /** 仅在 sWorker 串行线程上执行，统一发布不可变快照（含空事件清空旧快照）。 */
    private static void refreshRecommendationsOnWorker(boolean force) {
        long now = System.currentTimeMillis();
        RecSnapshot cur = sSnapshot;
        if (!force && cur.computedAtMs > 0L && (now - cur.computedAtMs) < SNAPSHOT_TTL_MS) {
            return;
        }
        ContextCollector collector = sCollector;
        Context appCtx = sAppCtx;
        if (collector == null || appCtx == null) {
            sSnapshot = RecSnapshot.EMPTY;
            return;
        }
        collector.syncIfNeeded(force);
        List<SmartScoreEngine.LaunchEvent> events = collector.loadRecentEvents();
        String curLoc = collector.getCurrentLocationKey();
        if (events.isEmpty()) {
            // 事件为空时必须显式发布空快照，清除旧缓存
            sSnapshot = new RecSnapshot(
                    Collections.<SmartScoreEngine.RecScore>emptyList(),
                    Collections.<String, Double>emptyMap(),
                    Collections.<AppMeta>emptyList(),
                    now,
                    curLoc);
            return;
        }

        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        boolean isWeekday = (dow != Calendar.SATURDAY && dow != Calendar.SUNDAY);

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

        // 在后台线程预解析 Top 32 可启动应用的组件名与标签，主线程 Hook 零 PackageManager IPC
        PackageManager pm = appCtx.getPackageManager();
        List<AppMeta> readyApps = new ArrayList<>(32);
        for (SmartScoreEngine.RecScore rs : computed) {
            if (readyApps.size() >= 32) break;
            try {
                Intent launch = pm.getLaunchIntentForPackage(rs.pkg);
                if (launch == null || launch.getComponent() == null) {
                    continue;
                }
                String label = resolveAppLabel(pm, rs.pkg);
                readyApps.add(new AppMeta(rs.pkg, launch.getComponent().flattenToString(), label));
            } catch (Throwable ignored) {
            }
        }

        sSnapshot = new RecSnapshot(
                Collections.unmodifiableList(computed),
                Collections.unmodifiableMap(map),
                Collections.unmodifiableList(readyApps),
                now,
                curLoc);
    }

    private static Map<String, Double> getRecScoreMapSnapshot() {
        return getSnapshotAndMaybeRefresh().scoreMap;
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

    /** 从本模块 UID 鉴权的 UsageStatsProvider 拉取权威配置并写入宿主私有偏好。 */
    private static boolean pullAuthoritativeConfig() {
        Context ctx = sAppCtx;
        if (ctx == null) return false;
        try {
            Bundle res = ctx.getContentResolver().call(
                    UsageStatsProvider.CONTENT_URI, UsageStatsProvider.METHOD_GET_CONFIG, null, null);
            if (res == null || !res.getBoolean(UsageStatsProvider.EXTRA_OK, false)) {
                return false;
            }
            SharedPreferences.Editor ed = getPrefs().edit();
            ed.putBoolean(KEY_ENABLE_REC, res.getBoolean(KEY_ENABLE_REC, true));
            ed.putBoolean(KEY_BLOCK_ADS, res.getBoolean(KEY_BLOCK_ADS, true));
            ed.putBoolean(KEY_ENABLE_RANK, res.getBoolean(KEY_ENABLE_RANK, true));
            ed.putBoolean(KEY_BLOCK_NOTIFY_PIN, res.getBoolean(KEY_BLOCK_NOTIFY_PIN, true));
            ed.putBoolean(KEY_ENABLE_GOOGLE_ENGINE, res.getBoolean(KEY_ENABLE_GOOGLE_ENGINE, true));
            ed.putBoolean(KEY_ENABLE_GOOGLE_BROWSER, res.getBoolean(KEY_ENABLE_GOOGLE_BROWSER, true));
            ed.putBoolean(KEY_BLOCK_H5_SUGGEST, res.getBoolean(KEY_BLOCK_H5_SUGGEST, true));
            ed.putInt(KEY_W_RECENCY, clampWeight(res.getInt(KEY_W_RECENCY, 35)));
            ed.putInt(KEY_W_FREQ, clampWeight(res.getInt(KEY_W_FREQ, 20)));
            ed.putInt(KEY_W_SLOT, clampWeight(res.getInt(KEY_W_SLOT, 25)));
            ed.putInt(KEY_W_LOC, clampWeight(res.getInt(KEY_W_LOC, 20)));
            ed.putString(KEY_BLACKLIST, res.getString(KEY_BLACKLIST, ""));
            boolean ok = ed.commit();
            Log.i(TAG, "config pulled from provider: ok=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "pullAuthoritativeConfig failed: " + t.getMessage());
            return false;
        }
    }

    private static int clampWeight(int v) {
        return Math.max(0, Math.min(100, v));
    }

    private static void replyState(String nonce, boolean saveAck) {
        if (sAppCtx == null) return;
        try {
            SharedPreferences p = getPrefs();
            Calendar cal = Calendar.getInstance();
            int hour = cal.get(Calendar.HOUR_OF_DAY);
            int dow = cal.get(Calendar.DAY_OF_WEEK);
            boolean weekday = (dow != Calendar.SATURDAY && dow != Calendar.SUNDAY);
            RecSnapshot snap = sSnapshot;
            String curLoc = !TextUtils.isEmpty(snap.locKey)
                    ? snap.locKey
                    : (sCollector != null ? sCollector.getCurrentLocationKey() : "");

            Map<String, String> labelByPkg = new HashMap<>();
            for (AppMeta m : snap.readyApps) {
                labelByPkg.put(m.pkg, m.label);
            }

            StringBuilder recPreview = new StringBuilder();
            int shown = 0;
            for (SmartScoreEngine.RecScore rs : snap.recs) {
                if (shown >= 12) break;
                String label = labelByPkg.get(rs.pkg);
                if (label == null) continue;
                shown++;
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
            if (!TextUtils.isEmpty(nonce)) {
                resp.putExtra(EXTRA_QUERY_NONCE, nonce);
            }
            resp.putExtra(EXTRA_SAVE_ACK, saveAck);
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

    private static boolean safeSetDouble(Object obj, String field, double val) {
        try {
            findField(obj.getClass(), field).setDouble(obj, val);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeSetObject(Object obj, String field, Object val) {
        try {
            findField(obj.getClass(), field).set(obj, val);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeSetBoolean(Object obj, String field, boolean val) {
        try {
            findField(obj.getClass(), field).setBoolean(obj, val);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
