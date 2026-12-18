package com.ooxxcc.qsbsmart;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.text.TextUtils;

/**
 * 安全的本地使用统计与配置权威源 Provider（仅放行 com.android.quicksearchbox 与自身）：
 * 1. METHOD_QUERY_EVENTS：以有界环形缓冲读取近期前台启动事件，避免大窗口全量装箱；
 * 2. METHOD_GET_CONFIG：向全局搜索进程提供配置页持久化的权威配置快照，杜绝未鉴权广播篡改。
 */
public class UsageStatsProvider extends ContentProvider {

    public static final String AUTHORITY = "com.ooxxcc.qsbsmart.usage";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY);
    public static final String METHOD_QUERY_EVENTS = "query_events";
    public static final String METHOD_GET_CONFIG = "get_config";
    public static final String EXTRA_START_TS = "start_ts";
    public static final String EXTRA_END_TS = "end_ts";
    public static final String EXTRA_OK = "ok";
    public static final String EXTRA_PKGS = "pkgs";
    public static final String EXTRA_TS = "ts";

    public static final String UI_CONFIG_PREF = "qsb_smart_ui_cfg";
    public static final String KEY_HAS_SAVED = "_has_saved";

    private static final int EVENT_ACTIVITY_RESUMED = 1;
    private static final int MAX_BATCH = 4000;

    @Override
    public boolean onCreate() {
        return true;
    }

    public static boolean hasUsageStatsPermission(Context ctx) {
        if (ctx == null) return false;
        try {
            AppOpsManager aom = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return false;
            int mode;
            if (Build.VERSION.SDK_INT >= 29) {
                mode = aom.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(), ctx.getPackageName());
            } else {
                mode = aom.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(), ctx.getPackageName());
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean isCallerAllowed(Context ctx) {
        int callingUid = Binder.getCallingUid();
        if (callingUid == Process.myUid()) return true;
        if (ctx == null) return false;
        try {
            String[] pkgs = ctx.getPackageManager().getPackagesForUid(callingUid);
            if (pkgs != null) {
                for (String p : pkgs) {
                    if (MainHook.PKG_QSB.equals(p)) {
                        return true;
                    }
                }
            }
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(MainHook.PKG_QSB, 0);
            return ai != null && ai.uid == callingUid;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        if (!isCallerAllowed(ctx)) {
            throw new SecurityException("Unauthorized caller for UsageStatsProvider");
        }
        if (METHOD_GET_CONFIG.equals(method)) {
            return readAuthoritativeConfig(ctx);
        }
        if (!METHOD_QUERY_EVENTS.equals(method)) {
            return null;
        }
        Bundle out = new Bundle();
        if (ctx == null || !hasUsageStatsPermission(ctx)) {
            out.putBoolean(EXTRA_OK, false);
            return out;
        }
        long now = System.currentTimeMillis();
        long startTs = extras != null ? extras.getLong(EXTRA_START_TS, now - 14L * 86400_000L) : (now - 14L * 86400_000L);
        long endTs = extras != null ? extras.getLong(EXTRA_END_TS, now) : now;
        if (startTs >= endTs) {
            out.putBoolean(EXTRA_OK, true);
            out.putStringArray(EXTRA_PKGS, new String[0]);
            out.putLongArray(EXTRA_TS, new long[0]);
            return out;
        }

        try {
            UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) {
                out.putBoolean(EXTRA_OK, false);
                return out;
            }
            UsageEvents events = usm.queryEvents(startTs, endTs);
            if (events == null) {
                out.putBoolean(EXTRA_OK, false);
                return out;
            }
            // 定长原始数组环形缓冲，保留最新 MAX_BATCH 条，避免无界列表与 Long 装箱
            String[] ringPkgs = new String[MAX_BATCH];
            long[] ringTs = new long[MAX_BATCH];
            int writeIdx = 0;
            int totalAccepted = 0;

            UsageEvents.Event ev = new UsageEvents.Event();
            String prevPkg = "";
            long prevTs = 0L;
            while (events.hasNextEvent()) {
                events.getNextEvent(ev);
                if (ev.getEventType() != EVENT_ACTIVITY_RESUMED) continue;
                String pkg = ev.getPackageName();
                long ts = ev.getTimeStamp();
                if (TextUtils.isEmpty(pkg)) continue;
                if (pkg.equals(prevPkg) && (ts - prevTs) < 8000L) continue;
                prevPkg = pkg;
                prevTs = ts;
                ringPkgs[writeIdx] = pkg;
                ringTs[writeIdx] = ts;
                writeIdx = (writeIdx + 1) % MAX_BATCH;
                totalAccepted++;
            }

            int count = Math.min(totalAccepted, MAX_BATCH);
            String[] pkgArr = new String[count];
            long[] tsArr = new long[count];
            int startPos = totalAccepted > MAX_BATCH ? writeIdx : 0;
            for (int i = 0; i < count; i++) {
                int idx = (startPos + i) % MAX_BATCH;
                pkgArr[i] = ringPkgs[idx];
                tsArr[i] = ringTs[idx];
            }
            out.putBoolean(EXTRA_OK, true);
            out.putStringArray(EXTRA_PKGS, pkgArr);
            out.putLongArray(EXTRA_TS, tsArr);
            return out;
        } catch (Throwable t) {
            out.putBoolean(EXTRA_OK, false);
            return out;
        }
    }

    private static Bundle readAuthoritativeConfig(Context ctx) {
        Bundle out = new Bundle();
        if (ctx == null) {
            out.putBoolean(EXTRA_OK, false);
            return out;
        }
        try {
            SharedPreferences p = ctx.getSharedPreferences(UI_CONFIG_PREF, Context.MODE_PRIVATE);
            if (!p.getBoolean(KEY_HAS_SAVED, false)) {
                out.putBoolean(EXTRA_OK, false);
                return out;
            }
            out.putBoolean(EXTRA_OK, true);
            out.putBoolean(MainHook.KEY_ENABLE_REC, p.getBoolean(MainHook.KEY_ENABLE_REC, true));
            out.putBoolean(MainHook.KEY_BLOCK_ADS, p.getBoolean(MainHook.KEY_BLOCK_ADS, true));
            out.putBoolean(MainHook.KEY_ENABLE_RANK, p.getBoolean(MainHook.KEY_ENABLE_RANK, true));
            out.putBoolean(MainHook.KEY_BLOCK_NOTIFY_PIN, p.getBoolean(MainHook.KEY_BLOCK_NOTIFY_PIN, true));
            out.putBoolean(MainHook.KEY_ENABLE_GOOGLE_ENGINE, p.getBoolean(MainHook.KEY_ENABLE_GOOGLE_ENGINE, true));
            out.putBoolean(MainHook.KEY_ENABLE_GOOGLE_BROWSER, p.getBoolean(MainHook.KEY_ENABLE_GOOGLE_BROWSER, true));
            out.putBoolean(MainHook.KEY_BLOCK_H5_SUGGEST, p.getBoolean(MainHook.KEY_BLOCK_H5_SUGGEST, true));
            out.putInt(MainHook.KEY_W_RECENCY, p.getInt(MainHook.KEY_W_RECENCY, 35));
            out.putInt(MainHook.KEY_W_FREQ, p.getInt(MainHook.KEY_W_FREQ, 20));
            out.putInt(MainHook.KEY_W_SLOT, p.getInt(MainHook.KEY_W_SLOT, 25));
            out.putInt(MainHook.KEY_W_LOC, p.getInt(MainHook.KEY_W_LOC, 20));
            out.putString(MainHook.KEY_BLACKLIST, p.getString(MainHook.KEY_BLACKLIST, ""));
        } catch (Throwable t) {
            out.putBoolean(EXTRA_OK, false);
        }
        return out;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
