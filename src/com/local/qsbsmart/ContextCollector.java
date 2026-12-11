package com.local.qsbsmart;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.location.Location;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 本地应用启动事件采集与持久化存储（运行在 com.android.quicksearchbox 进程内）：
 * 1. 增量拉取系统 UsageStatsManager.queryEvents()（首次回溯 14 天，后续每 5s 增量同步），
 *    捕获所有桌面/多任务/通知栏启动事件，不再局限于全局搜索内点击。
 * 2. 对近 5 分钟内新产生的启动事件自动附加当前零耗电位置标签（Wi-Fi SSID+BSSID 前缀，
 *    无 Wi-Fi 时读 PASSIVE_PROVIDER 30 分钟内缓存粗网格，兜底 "mobile"）。
 * 3. SQLite 仅保留近 14 天、最多 8000 条记录，读写耗时 < 5ms。
 */
public final class ContextCollector {

    private static final String TAG = MainHook.TAG;
    private static final String DB_NAME = "qsb_smart_usage.db";
    private static final int DB_VERSION = 1;
    private static final String TABLE = "launch_events";

    private static final long FOURTEEN_DAYS_MS = 14L * 24L * 3600L * 1000L;
    private static final long MIN_SYNC_INTERVAL_MS = 5000L;
    private static final long RECENT_LOC_WINDOW_MS = 5L * 60L * 1000L;
    private static final long PASSIVE_LOC_MAX_AGE_MS = 30L * 60L * 1000L;
    private static final int MAX_ROWS = 8000;
    private static final int EVENT_ACTIVITY_RESUMED = 1; // UsageEvents.Event.ACTIVITY_RESUMED / MOVE_TO_FOREGROUND

    private final Context mAppCtx;
    private final DbHelper mDbHelper;
    private long mLastSyncWallMs = 0L;
    private long mLastSyncedEventTs = 0L;
    private String mLastKnownLocKey = "";
    private int mTotalEvents = 0;
    private int mLocTaggedEvents = 0;
    private boolean mUsageStatsAvailable = false;

    private static final class DbHelper extends SQLiteOpenHelper {
        DbHelper(Context ctx) {
            super(ctx, DB_NAME, null, DB_VERSION);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "pkg TEXT NOT NULL,"
                    + "ts INTEGER NOT NULL,"
                    + "hour INTEGER NOT NULL,"
                    + "weekday INTEGER NOT NULL,"
                    + "loc_key TEXT NOT NULL DEFAULT ''"
                    + ")");
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_pkg_ts ON " + TABLE + "(pkg, ts)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_ts ON " + TABLE + "(ts)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            // 暂无需迁移
        }
    }

    public ContextCollector(Context appCtx) {
        this.mAppCtx = appCtx.getApplicationContext();
        this.mDbHelper = new DbHelper(this.mAppCtx);
        initLastSyncedTs();
    }

    private void initLastSyncedTs() {
        try {
            SQLiteDatabase db = mDbHelper.getReadableDatabase();
            try (Cursor c = db.rawQuery("SELECT MAX(ts), COUNT(*), SUM(CASE WHEN loc_key != '' THEN 1 ELSE 0 END) FROM " + TABLE, null)) {
                if (c.moveToFirst()) {
                    mLastSyncedEventTs = c.isNull(0) ? 0L : c.getLong(0);
                    mTotalEvents = c.getInt(1);
                    mLocTaggedEvents = c.isNull(2) ? 0 : c.getInt(2);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "initLastSyncedTs failed: " + t.getMessage());
        }
    }

    /**
     * 增量从系统 UsageStatsManager 同步启动事件。
     */
    public synchronized void syncIfNeeded(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - mLastSyncWallMs) < MIN_SYNC_INTERVAL_MS) {
            return;
        }
        mLastSyncWallMs = now;
        mLastKnownLocKey = resolveCurrentLocationKey(mAppCtx);

        long startTs = mLastSyncedEventTs > 0
                ? Math.max(mLastSyncedEventTs + 1L, now - FOURTEEN_DAYS_MS)
                : (now - FOURTEEN_DAYS_MS);
        if (startTs >= now) {
            return;
        }

        List<SmartScoreEngine.LaunchEvent> batch = new ArrayList<>();
        long maxTs = mLastSyncedEventTs;
        int rawEventCount = 0;
        boolean directOk = false;

        try {
            UsageStatsManager usm = (UsageStatsManager) mAppCtx.getSystemService(Context.USAGE_STATS_SERVICE);
            UsageEvents events = (usm != null) ? usm.queryEvents(startTs, now) : null;
            if (events != null) {
                UsageEvents.Event ev = new UsageEvents.Event();
                String prevPkg = "";
                long prevTs = 0L;
                Calendar cal = Calendar.getInstance();
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev);
                    rawEventCount++;
                    if (ev.getEventType() != EVENT_ACTIVITY_RESUMED) {
                        continue;
                    }
                    String pkg = ev.getPackageName();
                    long ts = ev.getTimeStamp();
                    if (TextUtils.isEmpty(pkg)) continue;
                    // 去重：同一应用 8 秒内的连续 Activity 切换记作一次使用
                    if (pkg.equals(prevPkg) && (ts - prevTs) < 8000L) {
                        continue;
                    }
                    prevPkg = pkg;
                    prevTs = ts;
                    if (ts > maxTs) maxTs = ts;

                    cal.setTimeInMillis(ts);
                    int hour = cal.get(Calendar.HOUR_OF_DAY);
                    int dow = cal.get(Calendar.DAY_OF_WEEK);
                    boolean isWeekday = (dow != Calendar.SATURDAY && dow != Calendar.SUNDAY);
                    String locKey = (now - ts) <= RECENT_LOC_WINDOW_MS ? mLastKnownLocKey : "";
                    batch.add(new SmartScoreEngine.LaunchEvent(pkg, ts, hour, isWeekday, locKey));
                }
                if (rawEventCount > 0) {
                    directOk = true;
                }
            }
        } catch (SecurityException se) {
            Log.w(TAG, "Direct UsageStats unavailable, will try module provider: " + se.getMessage());
        } catch (Throwable t) {
            Log.e(TAG, "syncIfNeeded direct error", t);
        }

        // Android 17+ 宿主未声明 PACKAGE_USAGE_STATS 时回退到本模块合法授权的 UsageStatsProvider
        boolean providerOk = false;
        if (!directOk) {
            try {
                Bundle req = new Bundle();
                req.putLong(UsageStatsProvider.EXTRA_START_TS, startTs);
                req.putLong(UsageStatsProvider.EXTRA_END_TS, now);
                Bundle res = mAppCtx.getContentResolver().call(
                        UsageStatsProvider.CONTENT_URI, UsageStatsProvider.METHOD_QUERY_EVENTS, null, req);
                if (res != null && res.getBoolean(UsageStatsProvider.EXTRA_OK, false)) {
                    providerOk = true;
                    String[] pkgs = res.getStringArray(UsageStatsProvider.EXTRA_PKGS);
                    long[] tss = res.getLongArray(UsageStatsProvider.EXTRA_TS);
                    if (pkgs != null && tss != null) {
                        int n = Math.min(pkgs.length, tss.length);
                        Calendar cal = Calendar.getInstance();
                        for (int i = 0; i < n; i++) {
                            String pkg = pkgs[i];
                            long ts = tss[i];
                            if (TextUtils.isEmpty(pkg)) continue;
                            if (ts > maxTs) maxTs = ts;
                            cal.setTimeInMillis(ts);
                            int hour = cal.get(Calendar.HOUR_OF_DAY);
                            int dow = cal.get(Calendar.DAY_OF_WEEK);
                            boolean isWeekday = (dow != Calendar.SATURDAY && dow != Calendar.SUNDAY);
                            String locKey = (now - ts) <= RECENT_LOC_WINDOW_MS ? mLastKnownLocKey : "";
                            batch.add(new SmartScoreEngine.LaunchEvent(pkg, ts, hour, isWeekday, locKey));
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "UsageStatsProvider fallback failed: " + t.getMessage());
            }
        }

        mUsageStatsAvailable = directOk || providerOk || mTotalEvents > 0;

        if (!batch.isEmpty()) {
            try {
                SQLiteDatabase db = mDbHelper.getWritableDatabase();
                db.beginTransaction();
                try {
                    ContentValues cv = new ContentValues();
                    for (SmartScoreEngine.LaunchEvent item : batch) {
                        cv.clear();
                        cv.put("pkg", item.pkg);
                        cv.put("ts", item.timestampMs);
                        cv.put("hour", item.hourOfDay);
                        cv.put("weekday", item.isWeekday ? 1 : 0);
                        cv.put("loc_key", item.locKey);
                        db.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE);
                    }
                    // 清理 14 天以前过期数据
                    long cutoff = now - FOURTEEN_DAYS_MS;
                    db.delete(TABLE, "ts < ?", new String[]{String.valueOf(cutoff)});
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
                trimOverflowRows(db);
                mLastSyncedEventTs = maxTs;
                initLastSyncedTs();
                Log.i(TAG, "synced " + batch.size() + " launch events (" + (providerOk ? "provider" : "direct")
                        + "), total=" + mTotalEvents + " locTagged=" + mLocTaggedEvents + " curLoc=" + mLastKnownLocKey);
            } catch (Throwable t) {
                Log.e(TAG, "syncIfNeeded db error", t);
            }
        }
    }

    /**
     * 手动补充记录一次即时启动（例如在全局搜索中点击打开某应用时），附带精确当前位置标签。
     */
    public synchronized void recordDirectLaunch(String pkg) {
        if (TextUtils.isEmpty(pkg)) return;
        try {
            long now = System.currentTimeMillis();
            mLastKnownLocKey = resolveCurrentLocationKey(mAppCtx);
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(now);
            int hour = cal.get(Calendar.HOUR_OF_DAY);
            int dow = cal.get(Calendar.DAY_OF_WEEK);
            boolean isWeekday = (dow != Calendar.SATURDAY && dow != Calendar.SUNDAY);

            SQLiteDatabase db = mDbHelper.getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("pkg", pkg);
            cv.put("ts", now);
            cv.put("hour", hour);
            cv.put("weekday", isWeekday ? 1 : 0);
            cv.put("loc_key", mLastKnownLocKey);
            db.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE);
            mTotalEvents++;
            if (!mLastKnownLocKey.isEmpty()) mLocTaggedEvents++;
        } catch (Throwable t) {
            Log.w(TAG, "recordDirectLaunch failed: " + t.getMessage());
        }
    }

    public synchronized List<SmartScoreEngine.LaunchEvent> loadRecentEvents() {
        List<SmartScoreEngine.LaunchEvent> list = new ArrayList<>();
        try {
            long cutoff = System.currentTimeMillis() - FOURTEEN_DAYS_MS;
            SQLiteDatabase db = mDbHelper.getReadableDatabase();
            try (Cursor c = db.query(TABLE,
                    new String[]{"pkg", "ts", "hour", "weekday", "loc_key"},
                    "ts >= ?",
                    new String[]{String.valueOf(cutoff)},
                    null, null, "ts DESC", String.valueOf(MAX_ROWS))) {
                while (c.moveToNext()) {
                    list.add(new SmartScoreEngine.LaunchEvent(
                            c.getString(0),
                            c.getLong(1),
                            c.getInt(2),
                            c.getInt(3) == 1,
                            c.getString(4)));
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "loadRecentEvents error", t);
        }
        return list;
    }

    public synchronized void clearAllEvents() {
        try {
            SQLiteDatabase db = mDbHelper.getWritableDatabase();
            db.delete(TABLE, null, null);
            mLastSyncedEventTs = 0L;
            mTotalEvents = 0;
            mLocTaggedEvents = 0;
        } catch (Throwable t) {
            Log.w(TAG, "clearAllEvents failed: " + t.getMessage());
        }
    }

    public String getCurrentLocationKey() {
        mLastKnownLocKey = resolveCurrentLocationKey(mAppCtx);
        return mLastKnownLocKey;
    }

    public int getTotalEvents() {
        return mTotalEvents;
    }

    public int getLocTaggedEvents() {
        return mLocTaggedEvents;
    }

    public boolean isUsageStatsAvailable() {
        return mUsageStatsAvailable;
    }

    private void trimOverflowRows(SQLiteDatabase db) {
        try {
            db.execSQL("DELETE FROM " + TABLE + " WHERE id NOT IN (SELECT id FROM " + TABLE + " ORDER BY ts DESC LIMIT " + MAX_ROWS + ")");
        } catch (Throwable ignored) {
        }
    }

    /**
     * 零耗电上下文位置识别：
     * 1. Wi-Fi 连接时取 SSID + BSSID 前 4 段（支持公司多 AP 漫游匹配，不暴露完整 MAC）。
     * 2. 无 Wi-Fi 时优先读 PASSIVE_PROVIDER 30 分钟内缓存位置，量化为 ~500m 网格。
     * 3. 蜂窝在线但无定位缓存时返回 "mobile"，离线返回 ""。
     */
    @SuppressWarnings("deprecation")
    public static String resolveCurrentLocationKey(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            boolean onWifi = false;
            boolean onCellular = false;
            if (cm != null) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps != null) {
                        onWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                        onCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                    }
                }
            }

            if (onWifi) {
                try {
                    WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        WifiInfo info = wm.getConnectionInfo();
                        if (info != null) {
                            String rawSsid = info.getSSID();
                            String ssid = "";
                            if (rawSsid != null && !rawSsid.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(rawSsid)) {
                                ssid = rawSsid.startsWith("\"") && rawSsid.endsWith("\"") && rawSsid.length() >= 2
                                        ? rawSsid.substring(1, rawSsid.length() - 1)
                                        : rawSsid;
                            }
                            String rawBssid = info.getBSSID();
                            String bssidPrefix = "";
                            if (rawBssid != null && !rawBssid.isEmpty() && !"02:00:00:00:00:00".equals(rawBssid)) {
                                String[] parts = rawBssid.toLowerCase(Locale.US).split(":");
                                if (parts.length >= 4) {
                                    bssidPrefix = parts[0] + ":" + parts[1] + ":" + parts[2] + ":" + parts[3];
                                } else {
                                    bssidPrefix = rawBssid.toLowerCase(Locale.US);
                                }
                            }
                            if (!ssid.isEmpty() || !bssidPrefix.isEmpty()) {
                                return "wifi:" + ssid + "|" + bssidPrefix;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                // 有 Wi-Fi 但未授定位权限读不到 SSID，退回被动地理网格或 "wifi:unknown"
                String geo = resolvePassiveGeoGrid(ctx);
                return !geo.isEmpty() ? geo : "wifi:connected";
            }

            String geo = resolvePassiveGeoGrid(ctx);
            if (!geo.isEmpty()) {
                return geo;
            }
            if (onCellular) {
                return "mobile";
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String resolvePassiveGeoGrid(Context ctx) {
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return "";
            Location loc = lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER);
            if (loc == null) return "";
            long ageMs = System.currentTimeMillis() - loc.getTime();
            if (ageMs < 0 || ageMs > PASSIVE_LOC_MAX_AGE_MS) {
                return "";
            }
            // 1 度约 111km，乘 200 量化到约 550m 粗网格
            int latBucket = (int) Math.round(loc.getLatitude() * 200.0);
            int lonBucket = (int) Math.round(loc.getLongitude() * 200.0);
            return "geo:" + latBucket + "," + lonBucket;
        } catch (Throwable ignored) {
            return "";
        }
    }
}
