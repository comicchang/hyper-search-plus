package com.local.qsbsmart;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 安全的本地使用统计代理 Provider（仅放行 com.android.quicksearchbox 与自身）：
 *
 * 根因背景：Android 17+ / HyperOS 4 要求进程必须在 Manifest 中显式声明
 * android.permission.PACKAGE_USAGE_STATS，否则 AppOpsService 会忽略对宿主
 * com.android.quicksearchbox 的 GET_USAGE_STATS 授权。
 * 本模块自身合法声明该权限并由用户在系统设置中授权后，通过此只读 Provider
 * 将去重后的近期前台启动事件同步给全局搜索进程内的 ContextCollector。
 */
public class UsageStatsProvider extends ContentProvider {

    public static final String AUTHORITY = "com.local.qsbsmart.usage";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY);
    public static final String METHOD_QUERY_EVENTS = "query_events";
    public static final String EXTRA_START_TS = "start_ts";
    public static final String EXTRA_END_TS = "end_ts";
    public static final String EXTRA_OK = "ok";
    public static final String EXTRA_PKGS = "pkgs";
    public static final String EXTRA_TS = "ts";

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

    private boolean isCallerAllowed() {
        int callingUid = Binder.getCallingUid();
        if (callingUid == Process.myUid()) return true;
        String caller = getCallingPackage();
        return MainHook.PKG_QSB.equals(caller) || MainHook.PKG_SELF.equals(caller);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!METHOD_QUERY_EVENTS.equals(method)) return null;
        if (!isCallerAllowed()) {
            throw new SecurityException("Unauthorized caller for UsageStatsProvider");
        }
        Context ctx = getContext();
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
            List<String> pkgs = new ArrayList<>();
            List<Long> tss = new ArrayList<>();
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
                pkgs.add(pkg);
                tss.add(ts);
            }
            // 超出上限时保留最新 MAX_BATCH 条
            int size = pkgs.size();
            int offset = size > MAX_BATCH ? (size - MAX_BATCH) : 0;
            int count = size - offset;
            String[] pkgArr = new String[count];
            long[] tsArr = new long[count];
            for (int i = 0; i < count; i++) {
                pkgArr[i] = pkgs.get(offset + i);
                tsArr[i] = tss.get(offset + i);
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
