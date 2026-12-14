package com.ooxxcc.qsbsmart;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.ooxxcc.evaui.EvaTelemetryViews.SectorTableView;
import com.ooxxcc.evaui.EvaTelemetryViews.TacticalSliderRow;
import com.ooxxcc.evaui.EvaTelemetryViews.TerminalLogView;
import com.ooxxcc.evaui.EvaTelemetryViews.WaveformTraceView;
import com.ooxxcc.evaui.EvaUi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.UUID;

/**
 * HyperSearchPlus 模块化配置界面（HyperOS Miuix 风格）：
 * - 本地私有 SharedPreferences 为配置权威源，保存后以无负载广播触发宿主拉取；
 * - 状态回包严格校验 query_nonce，仅在首次加载或保存确认时同步控件，不覆盖用户未保存编辑。
 */
public class ConfigActivity extends Activity {

    private EvaUi ui;
    private TextView mStatusBadge;
    private TextView mStatusBody;
    private TextView mGrantBtn;
    private Switch mSwGoogleEngine;
    private Switch mSwGoogleBrowser;
    private Switch mSwBlockH5Suggest;
    private Switch mSwRec;
    private Switch mSwAds;
    private Switch mSwRank;
    private Switch mSwNotify;
    private EditText mEtRecency;
    private EditText mEtFreq;
    private EditText mEtSlot;
    private EditText mEtLoc;
    private EditText mEtBlacklist;
    private TextView mRecPreview;
    private TerminalLogView mTraceView;
    private WaveformTraceView mBarView;
    private SectorTableView mRuleTable;
    private TacticalSliderRow mSliderRec;
    private TacticalSliderRow mSliderFreq;
    private TacticalSliderRow mSliderSlot;
    private TacticalSliderRow mSliderLoc;
    private boolean mRegistered = false;
    private boolean mFormHydrated = false;
    private String mExpectedNonce = "";
    private String mPendingSaveNonce = "";

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !MainHook.ACTION_STATE_RESULT.equals(intent.getAction())) {
                return;
            }
            String nonce = intent.getStringExtra(MainHook.EXTRA_QUERY_NONCE);
            if (mExpectedNonce.isEmpty() || !mExpectedNonce.equals(nonce)) {
                return;
            }
            renderState(intent, nonce);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ui = EvaUi.of(this);
        ui.applyWindow(this);
        buildUi();
        loadLocalUiConfig();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!mRegistered) {
            IntentFilter f = new IntentFilter(MainHook.ACTION_STATE_RESULT);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mReceiver, f);
            }
            mRegistered = true;
        }
        if (UsageStatsProvider.hasUsageStatsPermission(this)) {
            sendQsbAction(MainHook.ACTION_FORCE_SYNC);
        } else {
            sendQsbAction(MainHook.ACTION_QUERY_STATE);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (mRegistered) {
            unregisterReceiver(mReceiver);
            mRegistered = false;
        }
    }

    private void buildUi() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(ui.bg);
        outer.setFitsSystemWindows(true);
        outer.addView(ui.hazardBar(5));

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(ui.bg);
        page.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(28));
        ui.resetSectionCounter();

        LinearLayout telemetryRow = new LinearLayout(this);
        telemetryRow.setOrientation(LinearLayout.HORIZONTAL);
        telemetryRow.setGravity(Gravity.CENTER_VERTICAL);
        telemetryRow.addView(ui.mono("MAGI-04 // QSB.SMART", 10f, ui.accent, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView themeBtn = ui.chip(EvaUi.themeModeLabel(this), ui.surface, ui.text, ui.borderBright);
        themeBtn.setOnClickListener(v -> {
            EvaUi.cycleThemeMode(this);
            recreate();
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.rightMargin = ui.dp(6);
        telemetryRow.addView(themeBtn, tlp);

        TextView restartPill = ui.chip("REBOOT", ui.accentSoft, ui.accent, ui.accent);
        restartPill.setOnClickListener(v -> HyperUi.restartScopedApps(this, restartPill, this::persistLocalConfig, () -> {
            if (mStatusBadge != null) {
                mStatusBadge.postDelayed(() -> sendQsbAction(MainHook.ACTION_QUERY_STATE), 900L);
            }
        }));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.rightMargin = ui.dp(6);
        telemetryRow.addView(restartPill, rlp);

        mStatusBadge = ui.chip("○ SYNCING", ui.surface, ui.muted, ui.border);
        mStatusBadge.setOnClickListener(v -> openUsageAccessSettings());
        telemetryRow.addView(mStatusBadge);
        page.addView(telemetryRow, ui.lpMatchWrap(0, 10));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        View rail = new View(this);
        rail.setBackgroundColor(ui.accent);
        LinearLayout.LayoutParams railLp = new LinearLayout.LayoutParams(ui.dp(3), ui.dp(36));
        railLp.rightMargin = ui.dp(10);
        header.addView(rail, railLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView titleTv = ui.text("QSB.SMART", 23, ui.text, true);
        if (Build.VERSION.SDK_INT >= 21) titleTv.setLetterSpacing(0.08f);
        titleCol.addView(titleTv);
        TextView sub = ui.mono("NERV SEARCH ENGINE // Google 锁定 + 本地 Spotlight 重排", 10f, ui.muted, false);
        sub.setPadding(0, ui.dp(2), 0, 0);
        titleCol.addView(sub);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(header, ui.lpMatchWrap(0, 10));

        LinearLayout ruleBar = new LinearLayout(this);
        ruleBar.setOrientation(LinearLayout.HORIZONTAL);
        View ruleA = new View(this);
        ruleA.setBackgroundColor(ui.accent);
        ruleBar.addView(ruleA, new LinearLayout.LayoutParams(ui.dp(56), ui.dp(2)));
        View ruleB = new View(this);
        ruleB.setBackgroundColor(ui.border);
        LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(0, Math.max(1, ui.dp(1)), 1f);
        rblp.gravity = Gravity.BOTTOM;
        ruleBar.addView(ruleB, rblp);
        page.addView(ruleBar, ui.lpMatchWrap(0, 10));

        LinearLayout statusCard = ui.card(ui.accent);
        statusCard.setPadding(ui.dp(14), ui.dp(12), ui.dp(12), ui.dp(12));
        statusCard.addView(ui.mono("STATUS // QSB HOST LINK", 9.5f, ui.accent, true));
        mStatusBody = ui.text("正在连接全局搜索进程（com.android.quicksearchbox）…", 12.5f, ui.text, false);
        mStatusBody.setLineSpacing(ui.dp(2), 1f);
        mStatusBody.setPadding(0, ui.dp(4), 0, 0);
        statusCard.addView(mStatusBody, ui.lpMatchWrap(0, 8));

        mGrantBtn = ui.primaryButton("GRANT USAGE ACCESS // 授予使用情况权限");
        mGrantBtn.setOnClickListener(v -> openUsageAccessSettings());
        mGrantBtn.setVisibility(UsageStatsProvider.hasUsageStatsPermission(this) ? View.GONE : View.VISIBLE);
        statusCard.addView(mGrantBtn, ui.lpMatchWrap(0, 8));

        TextView guide = ui.text(
                "3 步上手：1. Vector 勾选作用域「搜索」  2. 点上方按钮授予本应用使用情况访问权限  3. 点「REBOOT」生效",
                11, ui.muted, false);
        guide.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        guide.setBackground(ui.chamfer(ui.surface, ui.border, 4));
        statusCard.addView(guide, ui.lpMatchWrap(0, 8));

        TextView restartBtn = ui.secondaryButton("REBOOT // 重启全局搜索");
        restartBtn.setOnClickListener(v -> HyperUi.restartScopedApps(this, restartBtn, this::persistLocalConfig, () -> {
            if (mStatusBadge != null) {
                mStatusBadge.postDelayed(() -> sendQsbAction(MainHook.ACTION_QUERY_STATE), 900L);
            }
        }));
        statusCard.addView(restartBtn);
        page.addView(statusCard);

        page.addView(ui.sectionHeader("Google 网页搜索与联想拦截", "WEB.SEARCH"));
        LinearLayout googleCard = ui.card();
        mSwGoogleEngine = new Switch(this);
        mSwGoogleEngine.setChecked(true);
        googleCard.addView(ui.switchRow("G", ui.accent,
                "默认切换为 Google 搜索引擎",
                "自动注入并锁定 Google；关闭后重启全局搜索彻底还原", mSwGoogleEngine));
        googleCard.addView(ui.divider());

        mSwGoogleBrowser = new Switch(this);
        mSwGoogleBrowser.setChecked(true);
        googleCard.addView(ui.switchRow("BRW", 0xFF34C759,
                "用系统默认浏览器打开搜索结果",
                "兼容新版全局搜索，拒绝强制跳内置浏览器", mSwGoogleBrowser));
        googleCard.addView(ui.divider());

        mSwBlockH5Suggest = new Switch(this);
        mSwBlockH5Suggest.setChecked(true);
        googleCard.addView(ui.switchRow("BLK", 0xFFFF9500,
                "本地屏蔽 H5 云端热词联想",
                "拦截 /searchapi/gsSugword，不上传搜索词", mSwBlockH5Suggest));
        page.addView(googleCard);

        page.addView(ui.sectionHeader("本地 Spotlight 推荐与搜索排序", "RANKING"));
        LinearLayout smartCard = ui.card();
        mSwRec = new Switch(this);
        mSwRec.setChecked(true);
        smartCard.addView(ui.switchRow("REC", 0xFF5856D6,
                "本地多维智能推荐",
                "按近 14 天频次、时段与 Wi-Fi 场景替代云端推荐", mSwRec));
        smartCard.addView(ui.divider());

        mSwAds = new Switch(this);
        mSwAds.setChecked(true);
        smartCard.addView(ui.switchRow("AD", ui.red,
                "干掉推荐栏广告与小游戏",
                "拦截云端下载推广位和内置小游戏插槽", mSwAds));
        smartCard.addView(ui.divider());

        mSwRank = new Switch(this);
        mSwRank.setChecked(true);
        smartCard.addView(ui.switchRow("TOP", 0xFF06B6D4,
                "搜索结果严格前缀优先",
                "6 级硬分层（清零云端热度）：如搜 in 时 Ingress 永远排在 Gemini 前", mSwRank));
        smartCard.addView(ui.divider());

        mSwNotify = new Switch(this);
        mSwNotify.setChecked(true);
        smartCard.addView(ui.switchRow("NTF", 0xFF8E8E93,
                "关闭未读通知强行置顶",
                "防止偶发通知把高频常用 App 顶出前排", mSwNotify));
        page.addView(smartCard);

        page.addView(ui.sectionHeader("推荐权重与黑名单", "WEIGHTS"));
        LinearLayout tuneCard = ui.card();
        tuneCard.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        LinearLayout wRow = new LinearLayout(this);
        wRow.setOrientation(LinearLayout.HORIZONTAL);
        mEtRecency = addWeightCol(wRow, "最近", "35", true);
        mEtFreq = addWeightCol(wRow, "频次", "20", true);
        mEtSlot = addWeightCol(wRow, "时段", "25", true);
        mEtLoc = addWeightCol(wRow, "位置", "20", false);
        tuneCard.addView(wRow, ui.lpMatchWrap(0, 12));

        tuneCard.addView(ui.mono("BLACKLIST // 推荐栏黑名单包名（逗号或换行分隔）", 10.5f, ui.muted, false), ui.lpMatchWrap(0, 6));
        mEtBlacklist = new EditText(this);
        mEtBlacklist.setHint("> com.example.rareapp");
        mEtBlacklist.setHintTextColor(ui.muted);
        mEtBlacklist.setTextColor(ui.text);
        mEtBlacklist.setTextSize(12.5f);
        mEtBlacklist.setTypeface(Typeface.MONOSPACE);
        mEtBlacklist.setMinLines(2);
        mEtBlacklist.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        mEtBlacklist.setBackground(ui.chamfer(ui.surface, ui.border, 4));
        tuneCard.addView(mEtBlacklist, ui.lpMatchWrap(0, 14));

        TextView saveBtn = ui.primaryButton("COMMIT // 保存并同步到全局搜索");
        saveBtn.setOnClickListener(v -> saveConfig());
        tuneCard.addView(saveBtn, ui.lpMatchWrap(0, 8));

        LinearLayout opRow = new LinearLayout(this);
        opRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView syncBtn = ui.secondaryButton("RECALC // 重算推荐");
        syncBtn.setOnClickListener(v -> {
            sendQsbAction(MainHook.ACTION_FORCE_SYNC);
            Toast.makeText(this, "已触发重新同步与打分", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams op1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        op1.rightMargin = ui.dp(6);
        opRow.addView(syncBtn, op1);

        TextView clearBtn = ui.secondaryButton("PURGE // 清空样本");
        clearBtn.setOnClickListener(v -> {
            sendQsbAction(MainHook.ACTION_CLEAR_DATA);
            Toast.makeText(this, "已清空历史样本，将从当前时刻起重新学习", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams op2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        op2.leftMargin = ui.dp(6);
        opRow.addView(clearBtn, op2);
        tuneCard.addView(opRow);
        page.addView(tuneCard);

        page.addView(ui.sectionHeader("排序权重遥测", "RANK.TELEMETRY"));
        LinearLayout rankCard = ui.card(ui.accent);
        rankCard.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        mBarView = ui.waveformBars(new float[]{0.35f, 0.2f, 0.25f, 0.2f, 0.5f, 0.3f}, 0.85f);
        mBarView.setEyebrow("WEIGHT DISTRIBUTION // 权重分布（前缀/拼音/首字母/模糊/频次/时段）");
        rankCard.addView(mBarView, ui.lpMatchWrap(0, 8));

        mSliderRec = ui.tacticalSlider("W.RECENCY // 最近权重", 0, 100, 5, weightFromEt(mEtRecency));
        mSliderRec.setOnChange(v -> mEtRecency.setText(String.valueOf(v)));
        rankCard.addView(mSliderRec);
        mSliderFreq = ui.tacticalSlider("W.FREQ // 频次权重", 0, 100, 5, weightFromEt(mEtFreq));
        mSliderFreq.setOnChange(v -> mEtFreq.setText(String.valueOf(v)));
        rankCard.addView(mSliderFreq);
        mSliderSlot = ui.tacticalSlider("W.SLOT // 时段权重", 0, 100, 5, weightFromEt(mEtSlot));
        mSliderSlot.setOnChange(v -> mEtSlot.setText(String.valueOf(v)));
        rankCard.addView(mSliderSlot);
        mSliderLoc = ui.tacticalSlider("W.LOC // 位置权重", 0, 100, 5, weightFromEt(mEtLoc));
        mSliderLoc.setOnChange(v -> mEtLoc.setText(String.valueOf(v)));
        rankCard.addView(mSliderLoc, ui.lpMatchWrap(0, 8));

        mRuleTable = ui.sectorTable("RULE", "TYPE", "STATE");
        rankCard.addView(mRuleTable, ui.lpMatchWrap(0, 8));
        page.addView(rankCard);

        page.addView(ui.sectionHeader("实时诊断", "TELEMETRY"));
        LinearLayout diagCard = ui.card();
        diagCard.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        diagCard.addView(ui.mono("TOP-12 // 推荐打分", 10.5f, ui.accent, true), ui.lpMatchWrap(0, 6));
        mRecPreview = ui.mono("// 等待读取…", 10.5f, ui.text, false);
        mRecPreview.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
        mRecPreview.setBackground(ui.chamfer(ui.surface, ui.border, 4));
        diagCard.addView(mRecPreview, ui.lpMatchWrap(0, 12));

        diagCard.addView(ui.mono("TRACE // 最近本地搜索重排记录", 10.5f, ui.accent, true), ui.lpMatchWrap(0, 6));
        mTraceView = ui.terminalLog(8);
        mTraceView.setLines(java.util.Arrays.asList("// 暂无搜索记录"));
        diagCard.addView(mTraceView, ui.lpMatchWrap(0, 12));
        page.addView(diagCard);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(ui.bg);
        scroll.addView(page);
        outer.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(outer);
    }

    private EditText addWeightCol(LinearLayout row, String label, String def, boolean gap) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView lb = ui.text(label, 12, ui.muted, false);
        lb.setGravity(Gravity.CENTER);
        col.addView(lb, ui.lpMatchWrap(0, 4));
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setGravity(Gravity.CENTER);
        et.setText(def);
        et.setTextColor(ui.text);
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setPadding(ui.dp(6), ui.dp(8), ui.dp(6), ui.dp(8));
        et.setBackground(ui.rounded(ui.surface, 0, 10));
        col.addView(et);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (gap) lp.rightMargin = ui.dp(8);
        row.addView(col, lp);
        return et;
    }

    private void loadLocalUiConfig() {
        SharedPreferences p = getSharedPreferences(UsageStatsProvider.UI_CONFIG_PREF, Context.MODE_PRIVATE);
        if (!p.getBoolean(UsageStatsProvider.KEY_HAS_SAVED, false)) {
            return;
        }
        mSwGoogleEngine.setChecked(p.getBoolean(MainHook.KEY_ENABLE_GOOGLE_ENGINE, true));
        mSwGoogleBrowser.setChecked(p.getBoolean(MainHook.KEY_ENABLE_GOOGLE_BROWSER, true));
        mSwBlockH5Suggest.setChecked(p.getBoolean(MainHook.KEY_BLOCK_H5_SUGGEST, true));
        mSwRec.setChecked(p.getBoolean(MainHook.KEY_ENABLE_REC, true));
        mSwAds.setChecked(p.getBoolean(MainHook.KEY_BLOCK_ADS, true));
        mSwRank.setChecked(p.getBoolean(MainHook.KEY_ENABLE_RANK, true));
        mSwNotify.setChecked(p.getBoolean(MainHook.KEY_BLOCK_NOTIFY_PIN, true));
        mEtRecency.setText(String.valueOf(p.getInt(MainHook.KEY_W_RECENCY, 35)));
        mEtFreq.setText(String.valueOf(p.getInt(MainHook.KEY_W_FREQ, 20)));
        mEtSlot.setText(String.valueOf(p.getInt(MainHook.KEY_W_SLOT, 25)));
        mEtLoc.setText(String.valueOf(p.getInt(MainHook.KEY_W_LOC, 20)));
        mEtBlacklist.setText(p.getString(MainHook.KEY_BLACKLIST, ""));
        mFormHydrated = true;
    }

    private void persistLocalConfig() {
        SharedPreferences.Editor ed = getSharedPreferences(
                UsageStatsProvider.UI_CONFIG_PREF, Context.MODE_PRIVATE).edit();
        ed.putBoolean(UsageStatsProvider.KEY_HAS_SAVED, true);
        ed.putBoolean(MainHook.KEY_ENABLE_GOOGLE_ENGINE, mSwGoogleEngine.isChecked());
        ed.putBoolean(MainHook.KEY_ENABLE_GOOGLE_BROWSER, mSwGoogleBrowser.isChecked());
        ed.putBoolean(MainHook.KEY_BLOCK_H5_SUGGEST, mSwBlockH5Suggest.isChecked());
        ed.putBoolean(MainHook.KEY_ENABLE_REC, mSwRec.isChecked());
        ed.putBoolean(MainHook.KEY_BLOCK_ADS, mSwAds.isChecked());
        ed.putBoolean(MainHook.KEY_ENABLE_RANK, mSwRank.isChecked());
        ed.putBoolean(MainHook.KEY_BLOCK_NOTIFY_PIN, mSwNotify.isChecked());
        ed.putInt(MainHook.KEY_W_RECENCY, clampWeight(parseInt(mEtRecency.getText().toString(), 35)));
        ed.putInt(MainHook.KEY_W_FREQ, clampWeight(parseInt(mEtFreq.getText().toString(), 20)));
        ed.putInt(MainHook.KEY_W_SLOT, clampWeight(parseInt(mEtSlot.getText().toString(), 25)));
        ed.putInt(MainHook.KEY_W_LOC, clampWeight(parseInt(mEtLoc.getText().toString(), 20)));
        ed.putString(MainHook.KEY_BLACKLIST, mEtBlacklist.getText().toString().trim());
        ed.commit();
    }

    private void renderState(Intent i, String nonce) {
        boolean usageOk = i.getBooleanExtra("usage_ok", false);
        boolean selfGranted = UsageStatsProvider.hasUsageStatsPermission(this);
        int totalEvents = i.getIntExtra("total_events", 0);
        int locEvents = i.getIntExtra("loc_events", 0);
        int blockedH5 = i.getIntExtra("google_blocked_count", 0);
        String curLoc = i.getStringExtra("cur_loc");
        String curSlot = i.getStringExtra("cur_time_slot");

        boolean ready = usageOk || (selfGranted && totalEvents > 0);
        mStatusBadge.setText(ready ? "● ONLINE" : "! PERM");
        mStatusBadge.setTextColor(ready ? ui.green : ui.red);
        mStatusBadge.setBackground(ui.chamfer(ready ? ui.greenSoft : ui.redSoft, ready ? ui.green : ui.red, 4));
        mGrantBtn.setVisibility(selfGranted ? View.GONE : View.VISIBLE);

        mStatusBody.setText("使用统计权限：" + (ready ? "已就绪" : (selfGranted ? "本应用已授权，点击下方「立即重算推荐」或重开搜索生效" : "未授权（点下方按钮为「全局搜索增强」打开使用情况访问权限）"))
                + "\n本地样本：" + totalEvents + " 条（含场景 " + locEvents + " 条） · 已拦云联想 " + blockedH5 + " 次"
                + "\n当前场景：" + (curSlot != null ? curSlot : "-") + " · " + (curLoc != null ? curLoc : "-"));

        boolean isSaveAck = i.getBooleanExtra(MainHook.EXTRA_SAVE_ACK, false)
                && !mPendingSaveNonce.isEmpty() && mPendingSaveNonce.equals(nonce);
        if (isSaveAck) {
            mPendingSaveNonce = "";
            Toast.makeText(this, "宿主已确认配置生效", Toast.LENGTH_SHORT).show();
        }

        // 仅在首次尚未加载本地表单时从宿主回包水合控件，避免打断用户未保存的编辑
        if (!mFormHydrated) {
            mSwGoogleEngine.setChecked(i.getBooleanExtra(MainHook.KEY_ENABLE_GOOGLE_ENGINE, true));
            mSwGoogleBrowser.setChecked(i.getBooleanExtra(MainHook.KEY_ENABLE_GOOGLE_BROWSER, true));
            mSwBlockH5Suggest.setChecked(i.getBooleanExtra(MainHook.KEY_BLOCK_H5_SUGGEST, true));
            mSwRec.setChecked(i.getBooleanExtra(MainHook.KEY_ENABLE_REC, true));
            mSwAds.setChecked(i.getBooleanExtra(MainHook.KEY_BLOCK_ADS, true));
            mSwRank.setChecked(i.getBooleanExtra(MainHook.KEY_ENABLE_RANK, true));
            mSwNotify.setChecked(i.getBooleanExtra(MainHook.KEY_BLOCK_NOTIFY_PIN, true));
            mEtRecency.setText(String.valueOf(i.getIntExtra(MainHook.KEY_W_RECENCY, 35)));
            mEtFreq.setText(String.valueOf(i.getIntExtra(MainHook.KEY_W_FREQ, 20)));
            mEtSlot.setText(String.valueOf(i.getIntExtra(MainHook.KEY_W_SLOT, 25)));
            mEtLoc.setText(String.valueOf(i.getIntExtra(MainHook.KEY_W_LOC, 20)));
            String bl = i.getStringExtra(MainHook.KEY_BLACKLIST);
            mEtBlacklist.setText(bl != null ? bl : "");
            mFormHydrated = true;
        }
        String rec = i.getStringExtra("rec_preview");
        if (rec != null) mRecPreview.setText(rec);
        String tr = i.getStringExtra("search_traces");
        if (tr != null) {
            mTraceView.setLines(new ArrayList<>(Arrays.asList(tr.split("\n"))));
        }
        float[] bars = new float[]{
                clampWeight(i.getIntExtra(MainHook.KEY_W_RECENCY, 35)) / 100f,
                clampWeight(i.getIntExtra(MainHook.KEY_W_FREQ, 20)) / 100f,
                clampWeight(i.getIntExtra(MainHook.KEY_W_SLOT, 25)) / 100f,
                clampWeight(i.getIntExtra(MainHook.KEY_W_LOC, 20)) / 100f,
                i.getBooleanExtra(MainHook.KEY_ENABLE_RANK, true) ? 0.55f : 0.15f,
                totalEvents > 0 ? Math.min(1f, locEvents / (float) totalEvents) : 0f
        };
        if (mBarView != null) mBarView.setBars(bars);
        refreshRuleTable();
    }

    private void refreshRuleTable() {
        if (mRuleTable == null) return;
        mRuleTable.clearRows();
        boolean usageOk = UsageStatsProvider.hasUsageStatsPermission(this);
        mRuleTable.addRow(usageOk ? ui.green : ui.red, "usage.access", "PERM", usageOk ? "GRANTED" : "DENIED");
        mRuleTable.addRow(mSwGoogleEngine.isChecked() ? ui.green : ui.muted,
                "engine.lock", "QSB", mSwGoogleEngine.isChecked() ? "GOOGLE" : "STOCK");
        mRuleTable.addRow(mSwRank.isChecked() ? ui.green : ui.muted,
                "prefix.rank", "QSB", mSwRank.isChecked() ? "STRICT" : "OFF");
        mRuleTable.addRow(mSwAds.isChecked() ? ui.green : ui.muted,
                "ads.banner", "QSB", mSwAds.isChecked() ? "BLOCK" : "PASS");
        mRuleTable.addRow(mSwBlockH5Suggest.isChecked() ? ui.green : ui.muted,
                "h5.suggest", "NET", mSwBlockH5Suggest.isChecked() ? "BLOCK" : "PASS");
        mRuleTable.addRow(mSwNotify.isChecked() ? ui.green : ui.muted,
                "notify.pin", "QSB", mSwNotify.isChecked() ? "BLOCK" : "PASS");
    }

    private static int weightFromEt(EditText et) {
        try {
            return clampWeight(Integer.parseInt(et.getText().toString().trim()));
        } catch (Exception e) {
            return 0;
        }
    }

    private void saveConfig() {
        persistLocalConfig();
        mFormHydrated = true;
        final String nonce = sendQsbAction(MainHook.ACTION_UPDATE_CONFIG);
        mPendingSaveNonce = nonce;
        Toast.makeText(this, "已保存本地配置，等待全局搜索确认…", Toast.LENGTH_SHORT).show();
        if (mStatusBadge != null) {
            mStatusBadge.postDelayed(() -> {
                if (nonce.equals(mPendingSaveNonce)) {
                    mPendingSaveNonce = "";
                    Toast.makeText(ConfigActivity.this,
                            "已保存到本地（全局搜索当前未响应，请下拉或重启全局搜索加载）",
                            Toast.LENGTH_LONG).show();
                }
            }, 2500L);
        }
    }

    private void openUsageAccessSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
            } catch (Throwable t2) {
                Toast.makeText(this, "请在系统设置中搜索「使用情况访问权限」并允许「全局搜索增强」", Toast.LENGTH_LONG).show();
            }
        }
    }

    private String sendQsbAction(String action) {
        String nonce = UUID.randomUUID().toString();
        mExpectedNonce = nonce;
        Intent i = new Intent(action);
        i.setPackage(MainHook.PKG_QSB);
        i.putExtra(MainHook.EXTRA_QUERY_NONCE, nonce);
        sendBroadcast(i);
        return nonce;
    }

    private static int clampWeight(int v) {
        return Math.max(0, Math.min(100, v));
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }
}
