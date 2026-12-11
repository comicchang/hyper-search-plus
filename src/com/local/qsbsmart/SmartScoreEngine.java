package com.local.qsbsmart;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯 Java 本地推荐与搜索排序算法引擎（无 Android 依赖，便于单元测试与离线回归）。
 *
 * 1. 多维推荐打分：
 *    综合近期指数衰减（Recency）、总频次（Frequency）、24h 滑动时段 + 工作日/周末（TimeSlot）
 *    以及零耗电位置围栏（Wi-Fi SSID/BSSID 漫游聚类 + 被动粗网格地理围栏）。
 * 2. 搜索硬分层排序：
 *    6 级硬匹配分层（每层间隔 1000 分，绝对防止全网热度或频次把子串匹配顶到前缀匹配前面），
 *    同层内彻底清零小米云端全网热度，只按本地推荐分 + 本地点击分 + 覆盖率决胜。
 */
public final class SmartScoreEngine {

    private static final double LN2 = Math.log(2.0);
    private static final double RECENCY_HALF_LIFE_HOURS = 36.0;
    private static final double CONTEXT_HALF_LIFE_HOURS = 168.0; // 7 天上下文半衰期
    private static final double SLOT_SIGMA_HOURS = 2.0;          // ±2 小时高斯时段窗
    private static final long MAX_EVENT_AGE_MS = 14L * 24L * 3600L * 1000L;

    public static final class Weights {
        public final double recency;
        public final double freq;
        public final double timeSlot;
        public final double location;

        public Weights(double recency, double freq, double timeSlot, double location) {
            this.recency = Math.max(0.0, recency);
            this.freq = Math.max(0.0, freq);
            this.timeSlot = Math.max(0.0, timeSlot);
            this.location = Math.max(0.0, location);
        }

        public static Weights defaults() {
            return new Weights(0.35, 0.20, 0.25, 0.20);
        }
    }

    public static final class LaunchEvent {
        public final String pkg;
        public final long timestampMs;
        public final int hourOfDay;   // 0..23
        public final boolean isWeekday;
        public final String locKey;   // 例如 "wifi:Xiaomi-Corp|aa:bb:cc:dd" / "geo:7991,23281" / "mobile" / ""

        public LaunchEvent(String pkg, long timestampMs, int hourOfDay, boolean isWeekday, String locKey) {
            this.pkg = pkg;
            this.timestampMs = timestampMs;
            this.hourOfDay = ((hourOfDay % 24) + 24) % 24;
            this.isWeekday = isWeekday;
            this.locKey = locKey != null ? locKey : "";
        }
    }

    public static final class RecScore {
        public final String pkg;
        public final double total;
        public final double recencyNorm;
        public final double freqNorm;
        public final double slotNorm;
        public final double locNorm;
        public final int launchCount;
        public final long lastUsedMs;

        public RecScore(String pkg, double total, double recencyNorm, double freqNorm,
                        double slotNorm, double locNorm, int launchCount, long lastUsedMs) {
            this.pkg = pkg;
            this.total = total;
            this.recencyNorm = recencyNorm;
            this.freqNorm = freqNorm;
            this.slotNorm = slotNorm;
            this.locNorm = locNorm;
            this.launchCount = launchCount;
            this.lastUsedMs = lastUsedMs;
        }
    }

    public static final class AppCandidate {
        public final String pkg;
        public final String title;
        public final List<String> aliases;
        public final String pinyin;
        public final String splitPinyin;
        public final String forShort;
        public final List<String> aliasPinyin;
        public final List<String> aliasForShort;
        public final double origScore;
        public final double localClickScore;

        public AppCandidate(String pkg, String title, List<String> aliases,
                            String pinyin, String splitPinyin, String forShort,
                            List<String> aliasPinyin, List<String> aliasForShort,
                            double origScore, double localClickScore) {
            this.pkg = pkg != null ? pkg : "";
            this.title = title != null ? title : "";
            this.aliases = aliases;
            this.pinyin = pinyin != null ? pinyin : "";
            this.splitPinyin = splitPinyin != null ? splitPinyin : "";
            this.forShort = forShort != null ? forShort : "";
            this.aliasPinyin = aliasPinyin;
            this.aliasForShort = aliasForShort;
            this.origScore = origScore;
            this.localClickScore = localClickScore;
        }
    }

    public static final class RankResult {
        public final int tier;
        public final double matchBonus;
        public final double personalScore;
        public final double finalScore;
        public final String tierLabel;

        public RankResult(int tier, double matchBonus, double personalScore, double finalScore, String tierLabel) {
            this.tier = tier;
            this.matchBonus = matchBonus;
            this.personalScore = personalScore;
            this.finalScore = finalScore;
            this.tierLabel = tierLabel;
        }
    }

    private static final class Accumulator {
        double recencySum;
        int count;
        double slotSum;
        double locMatchSum;
        double locTaggedSum;
        long lastUsedMs;
    }

    /**
     * 基于历史启动事件计算当前时刻、当前位置上下文下的应用推荐排序。
     */
    public static List<RecScore> computeRecommendations(
            List<LaunchEvent> events,
            long nowMs,
            int nowHour,
            boolean nowWeekday,
            String nowLocKey,
            Set<String> excludedPkgs,
            Weights weights) {
        if (events == null || events.isEmpty()) {
            return Collections.emptyList();
        }
        Weights w = weights != null ? weights : Weights.defaults();
        String curLoc = nowLocKey != null ? nowLocKey : "";
        boolean hasCurLoc = !curLoc.isEmpty();

        Map<String, Accumulator> accMap = new HashMap<>();
        for (LaunchEvent ev : events) {
            if (ev == null || ev.pkg == null || ev.pkg.isEmpty()) continue;
            if (excludedPkgs != null && excludedPkgs.contains(ev.pkg)) continue;
            long ageMs = nowMs - ev.timestampMs;
            if (ageMs < -60000L || ageMs > MAX_EVENT_AGE_MS) continue;
            double ageHours = Math.max(0.0, ageMs / 3600000.0);

            Accumulator acc = accMap.get(ev.pkg);
            if (acc == null) {
                acc = new Accumulator();
                accMap.put(ev.pkg, acc);
            }
            acc.count++;
            if (ev.timestampMs > acc.lastUsedMs) {
                acc.lastUsedMs = ev.timestampMs;
            }

            // 1. 近期指数衰减（36h 半衰期）
            acc.recencySum += Math.exp(-LN2 * ageHours / RECENCY_HALF_LIFE_HOURS);

            // 2. 时段 + 工作日/周末（7 天半衰期）
            double ctxDecay = Math.exp(-LN2 * ageHours / CONTEXT_HALF_LIFE_HOURS);
            int dHour = circularHourDiff(nowHour, ev.hourOfDay);
            double slotKernel = Math.exp(-0.5 * (dHour * dHour) / (SLOT_SIGMA_HOURS * SLOT_SIGMA_HOURS));
            double dayFactor = (ev.isWeekday == nowWeekday) ? 1.0 : 0.45;
            acc.slotSum += ctxDecay * slotKernel * dayFactor;

            // 3. 位置围栏相似度（有位置标签的事件参与条件占比计算）
            if (hasCurLoc && ev.locKey != null && !ev.locKey.isEmpty()) {
                acc.locTaggedSum += ctxDecay;
                double sim = matchLocation(curLoc, ev.locKey);
                if (sim > 0.0) {
                    acc.locMatchSum += ctxDecay * sim;
                }
            }
        }

        if (accMap.isEmpty()) {
            return Collections.emptyList();
        }

        double maxRecency = 0.0;
        double maxFreq = 0.0;
        double maxSlot = 0.0;
        double maxLoc = 0.0;

        Map<String, double[]> rawDims = new HashMap<>(accMap.size());
        for (Map.Entry<String, Accumulator> entry : accMap.entrySet()) {
            Accumulator acc = entry.getValue();
            double rVal = Math.log1p(acc.recencySum);
            double fVal = Math.log1p(acc.count);
            double sVal = Math.log1p(acc.slotSum);
            double lVal = 0.0;
            if (acc.locMatchSum > 0.0) {
                double ratio = acc.locMatchSum / Math.max(0.5, acc.locTaggedSum);
                // 兼顾“此地常用绝对次数”与“此地专属占比”
                lVal = Math.log1p(acc.locMatchSum) * (0.4 + 0.6 * Math.min(1.0, ratio));
            }
            rawDims.put(entry.getKey(), new double[]{rVal, fVal, sVal, lVal});
            if (rVal > maxRecency) maxRecency = rVal;
            if (fVal > maxFreq) maxFreq = fVal;
            if (sVal > maxSlot) maxSlot = sVal;
            if (lVal > maxLoc) maxLoc = lVal;
        }

        // 若当前没有位置信号命中，自动把位置权重折算给其余维度，避免总分整体缩水
        double effWRec = w.recency;
        double effWFreq = w.freq;
        double effWSlot = w.timeSlot;
        double effWLoc = (maxLoc > 1e-6) ? w.location : 0.0;
        double wSum = effWRec + effWFreq + effWSlot + effWLoc;
        if (wSum <= 1e-6) {
            effWRec = 1.0;
            wSum = 1.0;
        }

        List<RecScore> result = new ArrayList<>(accMap.size());
        for (Map.Entry<String, Accumulator> entry : accMap.entrySet()) {
            String pkg = entry.getKey();
            Accumulator acc = entry.getValue();
            double[] d = rawDims.get(pkg);
            double rNorm = maxRecency > 1e-6 ? d[0] / maxRecency : 0.0;
            double fNorm = maxFreq > 1e-6 ? d[1] / maxFreq : 0.0;
            double sNorm = maxSlot > 1e-6 ? d[2] / maxSlot : 0.0;
            double lNorm = maxLoc > 1e-6 ? d[3] / maxLoc : 0.0;
            double total = (effWRec * rNorm + effWFreq * fNorm + effWSlot * sNorm + effWLoc * lNorm) / wSum;
            result.add(new RecScore(pkg, total, rNorm, fNorm, sNorm, lNorm, acc.count, acc.lastUsedMs));
        }

        Collections.sort(result, new Comparator<RecScore>() {
            @Override
            public int compare(RecScore a, RecScore b) {
                int c = Double.compare(b.total, a.total);
                if (c != 0) return c;
                return Long.compare(b.lastUsedMs, a.lastUsedMs);
            }
        });
        return result;
    }

    /**
     * 位置标签相似度：
     * - 完全相同（同 Wi-Fi SSID+BSSID 或同地理网格或同 mobile）：1.0
     * - 同 Wi-Fi SSID 不同 AP（如公司办公楼跨层漫游）：0.85
     * - 相邻 500m 地理网格（切比雪夫距离 <= 1）：0.60
     */
    public static double matchLocation(String locA, String locB) {
        if (locA == null || locB == null || locA.isEmpty() || locB.isEmpty()) {
            return 0.0;
        }
        if (locA.equals(locB)) {
            return 1.0;
        }
        if (locA.startsWith("wifi:") && locB.startsWith("wifi:")) {
            String ssidA = extractWifiSsid(locA);
            String ssidB = extractWifiSsid(locB);
            if (!ssidA.isEmpty() && ssidA.equals(ssidB)) {
                return 0.85;
            }
            return 0.0;
        }
        if (locA.startsWith("geo:") && locB.startsWith("geo:")) {
            int[] gA = parseGeoBucket(locA);
            int[] gB = parseGeoBucket(locB);
            if (gA != null && gB != null) {
                int dist = Math.max(Math.abs(gA[0] - gB[0]), Math.abs(gA[1] - gB[1]));
                if (dist == 0) return 1.0;
                if (dist == 1) return 0.60;
            }
        }
        return 0.0;
    }

    private static String extractWifiSsid(String loc) {
        String body = loc.substring(5);
        int bar = body.indexOf('|');
        return (bar >= 0 ? body.substring(0, bar) : body).trim();
    }

    private static int[] parseGeoBucket(String loc) {
        try {
            String body = loc.substring(4);
            int comma = body.indexOf(',');
            if (comma <= 0) return null;
            int lat = Integer.parseInt(body.substring(0, comma).trim());
            int lon = Integer.parseInt(body.substring(comma + 1).trim());
            return new int[]{lat, lon};
        } catch (Exception ignored) {
            return null;
        }
    }

    public static int circularHourDiff(int h1, int h2) {
        int d = Math.abs(h1 - h2) % 24;
        return Math.min(d, 24 - d);
    }

    /**
     * 硬分层本地应用搜索排序：
     * - Tier 6 (6000): 完全匹配（标题或完整拼音）
     * - Tier 5 (5000): 标题前缀匹配（如 "in" -> "Ingress"）
     * - Tier 4 (4000): 拼音/首字母前缀、分词前缀或别名完全/前缀匹配（如 "wx" -> "微信"）
     * - Tier 3 (3000): 标题词边界前缀或别名拼音/首字母前缀
     * - Tier 2 (2000): 标题子串包含（如 "in" -> "Gemini"）
     * - Tier 1 (1000): 拼音/别名/包名子串包含
     * - Tier 0 (0): 兜底弱召回
     */
    public static RankResult computeSearchRank(String rawQuery, AppCandidate app, double recScoreNorm) {
        String q = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        String qCompact = stripSpaces(q);
        if (q.isEmpty()) {
            double personal = Math.min(650.0, Math.max(0.0, recScoreNorm) * 450.0
                    + Math.log1p(Math.max(0.0, app.localClickScore)) * 90.0);
            return new RankResult(0, 0.0, personal, personal, "T0");
        }

        String titleLower = app.title.trim().toLowerCase(Locale.ROOT);
        String titleCompact = stripSpaces(titleLower);
        String pinyinLower = stripSpaces(app.pinyin.toLowerCase(Locale.ROOT));
        String splitPinyinLower = app.splitPinyin.trim().toLowerCase(Locale.ROOT);
        String forShortLower = stripSpaces(app.forShort.toLowerCase(Locale.ROOT));

        int tier = 0;
        String tierLabel = "T0兜底";
        double coverage = 0.0;

        // Tier 6: 完全匹配
        if (!titleLower.isEmpty() && (titleLower.equals(q) || titleCompact.equals(qCompact))) {
            tier = 6;
            tierLabel = "T6完全";
            coverage = 1.0;
        } else if (!pinyinLower.isEmpty() && qCompact.length() >= 2 && pinyinLower.equals(qCompact)) {
            tier = 6;
            tierLabel = "T6全拼";
            coverage = 0.95;
        }
        // Tier 5: 标题前缀匹配
        else if (!titleLower.isEmpty() && (titleLower.startsWith(q) || (!qCompact.isEmpty() && titleCompact.startsWith(qCompact)))) {
            tier = 5;
            tierLabel = "T5前缀";
            coverage = Math.min(1.0, (double) qCompact.length() / Math.max(1, titleCompact.length()));
        }
        // Tier 4: 首字母/拼音前缀/分词前缀/别名精确或前缀
        else if (!forShortLower.isEmpty() && !qCompact.isEmpty() && forShortLower.startsWith(qCompact)) {
            tier = 4;
            tierLabel = "T4首字母";
            coverage = Math.min(1.0, (double) qCompact.length() / Math.max(1, forShortLower.length()));
        } else if (!pinyinLower.isEmpty() && !qCompact.isEmpty() && pinyinLower.startsWith(qCompact)) {
            tier = 4;
            tierLabel = "T4拼音前缀";
            coverage = Math.min(1.0, (double) qCompact.length() / Math.max(1, pinyinLower.length()));
        } else if (matchesAnyWordPrefix(splitPinyinLower, qCompact)) {
            tier = 4;
            tierLabel = "T4音节前缀";
            coverage = Math.min(1.0, (double) qCompact.length() / Math.max(1, pinyinLower.length()));
        } else if (matchesListExactOrPrefix(app.aliases, q, qCompact)) {
            tier = 4;
            tierLabel = "T4别名前缀";
            coverage = 0.7;
        }
        // Tier 3: 标题词边界/驼峰前缀，或别名拼音/首字母前缀
        else if (matchesWordOrCamelBoundary(app.title, q)) {
            tier = 3;
            tierLabel = "T3词边界";
            coverage = Math.min(1.0, (double) qCompact.length() / Math.max(1, titleCompact.length()));
        } else if (matchesListExactOrPrefix(app.aliasForShort, q, qCompact)
                || matchesListExactOrPrefix(app.aliasPinyin, q, qCompact)) {
            tier = 3;
            tierLabel = "T3别名拼音";
            coverage = 0.6;
        }
        // Tier 2: 标题子串包含（如 "in" -> "Gemini"）
        else if (!titleLower.isEmpty() && (titleLower.contains(q) || (!qCompact.isEmpty() && titleCompact.contains(qCompact)))) {
            tier = 2;
            tierLabel = "T2子串";
            coverage = Math.min(1.0, (double) qCompact.length() / Math.max(1, titleCompact.length()));
        }
        // Tier 1: 拼音/别名/包名子串包含
        else if ((!pinyinLower.isEmpty() && pinyinLower.contains(qCompact))
                || (!forShortLower.isEmpty() && forShortLower.contains(qCompact))
                || matchesListContains(app.aliases, q, qCompact)
                || matchesListContains(app.aliasPinyin, q, qCompact)
                || (!app.pkg.isEmpty() && app.pkg.toLowerCase(Locale.ROOT).contains(qCompact))) {
            tier = 1;
            tierLabel = "T1弱包含";
            coverage = 0.3;
        }

        double matchBonus = coverage * 120.0;
        double clampedRec = Math.max(0.0, Math.min(1.0, recScoreNorm));
        double personalScore = Math.min(650.0, clampedRec * 450.0
                + Math.log1p(Math.max(0.0, app.localClickScore)) * 90.0);
        double tieBreaker = Math.min(20.0, Math.max(0.0, app.origScore) * 0.2);
        double finalScore = tier * 1000.0 + matchBonus + personalScore + tieBreaker;
        return new RankResult(tier, matchBonus, personalScore, finalScore, tierLabel);
    }

    private static String stripSpaces(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean matchesAnyWordPrefix(String spacedText, String qCompact) {
        if (spacedText == null || spacedText.isEmpty() || qCompact == null || qCompact.isEmpty()) {
            return false;
        }
        String[] parts = spacedText.split("\\s+");
        // 检查从任意音节起拼出的前缀（支持首音节或跨音节前缀）
        if (parts.length > 0 && parts[0].startsWith(qCompact)) {
            return true;
        }
        for (int i = 0; i < parts.length; i++) {
            StringBuilder joined = new StringBuilder();
            for (int j = i; j < parts.length; j++) {
                joined.append(parts[j]);
                if (joined.length() >= qCompact.length()) {
                    if (joined.toString().startsWith(qCompact)) {
                        return i == 0 || parts[i].startsWith(qCompact);
                    }
                    break;
                }
            }
        }
        return false;
    }

    private static boolean matchesWordOrCamelBoundary(String rawTitle, String qLower) {
        if (rawTitle == null || rawTitle.isEmpty() || qLower == null || qLower.isEmpty()) {
            return false;
        }
        String lower = rawTitle.toLowerCase(Locale.ROOT);
        for (int i = 1; i < rawTitle.length(); i++) {
            char prev = rawTitle.charAt(i - 1);
            char cur = rawTitle.charAt(i);
            boolean boundary = (!Character.isLetterOrDigit(prev) && Character.isLetterOrDigit(cur))
                    || (Character.isLowerCase(prev) && Character.isUpperCase(cur));
            if (boundary && lower.startsWith(qLower, i)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesListExactOrPrefix(List<String> list, String q, String qCompact) {
        if (list == null || list.isEmpty()) return false;
        for (String s : list) {
            if (s == null || s.isEmpty()) continue;
            String low = s.trim().toLowerCase(Locale.ROOT);
            String comp = stripSpaces(low);
            if (low.startsWith(q) || (!qCompact.isEmpty() && comp.startsWith(qCompact))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesListContains(List<String> list, String q, String qCompact) {
        if (list == null || list.isEmpty()) return false;
        for (String s : list) {
            if (s == null || s.isEmpty()) continue;
            String low = s.trim().toLowerCase(Locale.ROOT);
            String comp = stripSpaces(low);
            if (low.contains(q) || (!qCompact.isEmpty() && comp.contains(qCompact))) {
                return true;
            }
        }
        return false;
    }
}
