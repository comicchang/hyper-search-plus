package com.local.qsbsmart;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * SmartScoreEngine 行为与契约单元测试（纯 JVM 运行，无外部依赖）。
 */
public final class SmartScoreEngineTest {

    private static int sPassed = 0;

    public static void main(String[] args) {
        testPrefixBeatsSubstringRegardlessOfHotScore();
        testSameTierDecidedByPersonalUsage();
        testChinesePinyinAndForShortRanking();
        testTimeOfDayAndMidnightWraparound();
        testLocationWifiRoamingAndHomeSwitch();
        testExcludedAndExpiredEvents();
        System.out.println("ALL " + sPassed + " TESTS PASSED");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ASSERT FAILED: " + msg);
        }
    }

    private static void testPrefixBeatsSubstringRegardlessOfHotScore() {
        SmartScoreEngine.AppCandidate ingress = new SmartScoreEngine.AppCandidate(
                "com.nianticproject.ingress", "Ingress", null,
                "ingress", "ingress", "i", null, null,
                14.17, 0.0);
        SmartScoreEngine.AppCandidate gemini = new SmartScoreEngine.AppCandidate(
                "com.google.android.apps.bard", "Gemini", null,
                "gemini", "gemini", "g", null, null,
                99.99, 50.0);

        // 即使 Gemini 个人分满格且原厂分极高，Ingress 为前缀匹配也必须排在前面
        SmartScoreEngine.RankResult rIngress = SmartScoreEngine.computeSearchRank("in", ingress, 0.0);
        SmartScoreEngine.RankResult rGemini = SmartScoreEngine.computeSearchRank("in", gemini, 1.0);

        assertTrue(rIngress.tier > rGemini.tier, "Ingress tier should beat Gemini tier");
        assertTrue(rIngress.finalScore > rGemini.finalScore,
                "Ingress (" + rIngress.finalScore + ") must beat Gemini (" + rGemini.finalScore + ") for query 'in'");
        sPassed++;
    }

    private static void testSameTierDecidedByPersonalUsage() {
        SmartScoreEngine.AppCandidate ingress = new SmartScoreEngine.AppCandidate(
                "com.nianticproject.ingress", "Ingress", null,
                "ingress", "ingress", "i", null, null,
                5.0, 3.0);
        SmartScoreEngine.AppCandidate instagram = new SmartScoreEngine.AppCandidate(
                "com.instagram.android", "Instagram", null,
                "instagram", "instagram", "i", null, null,
                25.0, 0.2);

        SmartScoreEngine.RankResult rIngress = SmartScoreEngine.computeSearchRank("in", ingress, 0.90);
        SmartScoreEngine.RankResult rInsta = SmartScoreEngine.computeSearchRank("in", instagram, 0.15);

        assertTrue(rIngress.tier == rInsta.tier, "Both prefix matches should share the same tier");
        assertTrue(rIngress.finalScore > rInsta.finalScore,
                "Higher personal usage app should win within the same prefix tier");
        sPassed++;
    }

    private static void testChinesePinyinAndForShortRanking() {
        SmartScoreEngine.AppCandidate wechat = new SmartScoreEngine.AppCandidate(
                "com.tencent.mm", "微信", Collections.singletonList("WeChat"),
                "weixin", "wei xin", "wx", null, null,
                10.0, 2.0);
        SmartScoreEngine.AppCandidate randomSub = new SmartScoreEngine.AppCandidate(
                "com.example.tool", "MyWXTool", null,
                "mywxtool", "mywxtool", "m", null, null,
                30.0, 5.0);

        SmartScoreEngine.RankResult rWechatWx = SmartScoreEngine.computeSearchRank("wx", wechat, 0.5);
        SmartScoreEngine.RankResult rToolWx = SmartScoreEngine.computeSearchRank("wx", randomSub, 0.9);
        assertTrue(rWechatWx.finalScore > rToolWx.finalScore,
                "Chinese forShort 'wx' (微信) should beat substring 'MyWXTool'");

        SmartScoreEngine.RankResult rWechatFull = SmartScoreEngine.computeSearchRank("weixin", wechat, 0.5);
        assertTrue(rWechatFull.tier == 6, "Full pinyin exact match should hit Tier 6");
        sPassed++;
    }

    private static void testTimeOfDayAndMidnightWraparound() {
        assertTrue(SmartScoreEngine.circularHourDiff(23, 1) == 2, "23:00 vs 01:00 diff should be 2h");
        assertTrue(SmartScoreEngine.circularHourDiff(0, 22) == 2, "00:00 vs 22:00 diff should be 2h");

        long now = 1_796_900_000_000L;
        long hourMs = 3600_000L;
        long dayMs = 24L * hourMs;
        List<SmartScoreEngine.LaunchEvent> events = new ArrayList<>();
        // 连续 5 天：早上 9 点开打卡 App，晚上 23 点开视频 App（同等次数与近期度）
        for (int d = 1; d <= 5; d++) {
            events.add(new SmartScoreEngine.LaunchEvent("com.work.checkin", now - d * dayMs, 9, true, ""));
            events.add(new SmartScoreEngine.LaunchEvent("com.night.video", now - d * dayMs, 23, true, ""));
        }

        List<SmartScoreEngine.RecScore> morning = SmartScoreEngine.computeRecommendations(
                events, now, 9, true, "", null, SmartScoreEngine.Weights.defaults());
        List<SmartScoreEngine.RecScore> night = SmartScoreEngine.computeRecommendations(
                events, now, 0, true, "", null, SmartScoreEngine.Weights.defaults());

        assertTrue("com.work.checkin".equals(morning.get(0).pkg),
                "At 09:00, checkin app should rank #1, got " + morning.get(0).pkg);
        assertTrue("com.night.video".equals(night.get(0).pkg),
                "At 00:00 (1h from 23:00), night video app should rank #1, got " + night.get(0).pkg);
        sPassed++;
    }

    private static void testLocationWifiRoamingAndHomeSwitch() {
        assertTrue(SmartScoreEngine.matchLocation("wifi:Corp|aa:bb:cc:11", "wifi:Corp|aa:bb:cc:99") > 0.8,
                "Same SSID different AP should yield strong roaming similarity");
        assertTrue(SmartScoreEngine.matchLocation("geo:8000,23200", "geo:8001,23200") > 0.5,
                "Adjacent 500m geo grid should yield positive similarity");
        assertTrue(SmartScoreEngine.matchLocation("wifi:Corp|aa:bb", "wifi:Home|cc:dd") == 0.0,
                "Different SSIDs should not match");

        long now = 1_796_900_000_000L;
        long dayMs = 24L * 3600_000L;
        List<SmartScoreEngine.LaunchEvent> events = new ArrayList<>();
        for (int d = 1; d <= 4; d++) {
            events.add(new SmartScoreEngine.LaunchEvent("com.corp.feishu", now - d * dayMs, 14, true, "wifi:Xiaomi-Corp|aa:bb:cc:11"));
            events.add(new SmartScoreEngine.LaunchEvent("com.home.mijia", now - d * dayMs, 14, true, "wifi:Home-5G|11:22:33:44"));
        }

        // 切到公司另一楼层 AP
        List<SmartScoreEngine.RecScore> atCorp = SmartScoreEngine.computeRecommendations(
                events, now, 14, true, "wifi:Xiaomi-Corp|aa:bb:cc:99", null, SmartScoreEngine.Weights.defaults());
        assertTrue("com.corp.feishu".equals(atCorp.get(0).pkg),
                "On corp roaming AP, corp app must rank #1, got " + atCorp.get(0).pkg);

        // 回到家里 Wi-Fi
        List<SmartScoreEngine.RecScore> atHome = SmartScoreEngine.computeRecommendations(
                events, now, 14, true, "wifi:Home-5G|11:22:33:44", null, SmartScoreEngine.Weights.defaults());
        assertTrue("com.home.mijia".equals(atHome.get(0).pkg),
                "On home Wi-Fi, home app must rank #1, got " + atHome.get(0).pkg);

        // 无位置上下文时平稳退化不崩溃
        List<SmartScoreEngine.RecScore> noLoc = SmartScoreEngine.computeRecommendations(
                events, now, 14, true, "", null, SmartScoreEngine.Weights.defaults());
        assertTrue(noLoc.size() == 2, "Without location, both apps should still be scored");
        sPassed++;
    }

    private static void testExcludedAndExpiredEvents() {
        long now = 1_796_900_000_000L;
        long dayMs = 24L * 3600_000L;
        List<SmartScoreEngine.LaunchEvent> events = Arrays.asList(
                new SmartScoreEngine.LaunchEvent("com.blocked.app", now - 1000L, 11, true, ""),
                new SmartScoreEngine.LaunchEvent("com.expired.app", now - 20L * dayMs, 11, true, ""),
                new SmartScoreEngine.LaunchEvent("com.valid.app", now - dayMs, 11, true, "")
        );
        Set<String> excluded = new HashSet<>(Collections.singletonList("com.blocked.app"));
        List<SmartScoreEngine.RecScore> res = SmartScoreEngine.computeRecommendations(
                events, now, 11, true, "", excluded, SmartScoreEngine.Weights.defaults());
        assertTrue(res.size() == 1 && "com.valid.app".equals(res.get(0).pkg),
                "Only valid non-excluded recent app should remain");
        sPassed++;
    }
}
