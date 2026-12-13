package com.ooxxcc.qsbsmart;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 模块 1（Google 网页搜索与联想拦截）：
 * - 注入 Google 搜索引擎并自动选中（带缓存回写与 dirty 守卫，零热循环写盘）
 * - 回车搜索直接转发至系统默认浏览器（兼容 QSB 13.1.0+ V2.j1 与旧版 V2.p1）
 * - 本地拦截 /searchapi/gsSugword H5 云端热词联想请求，返回空 JSON 且零明文日志
 *
 * 所有子能力均由 MainHook 运行时开关门控，关闭后零开销放行原厂逻辑。
 */
final class GoogleSearchHook {

    private static final String TAG = "HyperSearchPlus:Google";
    private static final String ITEM_CLASS = "com.android.quicksearchbox.xiaomi.searchengine.h";
    private static final String ITEM_FIELD_NAME = "a";
    private static final String ENGINE_PROVIDER_CLASS = "com.android.quicksearchbox.xiaomi.searchengine.c";
    private static final String PROVIDER_FIELD_DATA = "d";
    private static final String DATA_FIELD_SEARCHBOX_SCENE = "b";
    private static final String DATA_FIELD_HOTLIST_SCENE = "c";
    private static final String DATA_FIELD_ENGINE_NAME_MAP = "d";
    private static final String SCENE_FIELD_ENGINE_MAP = "a";
    private static final String SCENE_FIELD_VISIBLE_COUNT = "c";

    private static final String GOOGLE_ENGINE_NAME = "google";
    private static final String GOOGLE_CHANNEL = "google";
    private static final String GOOGLE_SEARCH_URL = "https://www.google.com/search?q={searchTerms}";
    private static final boolean GOOGLE_SHOW_ICON = false;
    private static final String GOOGLE_DISPLAY_NAME = "谷歌";
    private static final String SUGGEST_PATH = "/searchapi/gsSugword";

    private static final String PREF_CURRENT_ENGINE = "current_engine";
    private static final String PREF_CLIENT_SCENE_INFO = "client_scene_info";
    private static final String PREF_ENGINE_CLICK_COUNT = "engine_click_count";

    private static volatile Object sGoogleItem;
    private static volatile ClassLoader sHostClassLoader;
    private static final byte[] EMPTY_SUGGESTION_BODY = "{\"data\":[]}".getBytes(StandardCharsets.UTF_8);
    private static final Object sGoogleItemLock = new Object();
    private static final Set<String> sHookedSignatures = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger sBlockedRequests = new AtomicInteger();
    private static final AtomicInteger sAutoSelectCount = new AtomicInteger();

    private GoogleSearchHook() {
    }

    static int getBlockedSuggestCount() {
        return sBlockedRequests.get();
    }

    static void install(XC_LoadPackage.LoadPackageParam lpp) {
        sHostClassLoader = lpp.classLoader;
        hookSearchEngineRegistry(lpp);
        hookEngineDataSetParse(lpp);
        hookEnginePrefsRead(lpp);
        hookGoogleSubmission(lpp);
        hookSuggestionNetwork(lpp);
    }

    private static void hookSearchEngineRegistry(XC_LoadPackage.LoadPackageParam lpp) {
        try {
            XposedHelpers.findClass(ITEM_CLASS, lpp.classLoader);
            XposedHelpers.findAndHookMethod(ENGINE_PROVIDER_CLASS, lpp.classLoader, "b", Context.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!MainHook.isGoogleEngineEnabled()) return;
                    try {
                        registerLoadedEngines(param.getResult());
                    } catch (Throwable t) {
                        log("engine register failed", t);
                    }
                }
            });
            log("hooked engine-registry");
        } catch (Throwable t) {
            log("hook engine-registry failed", t);
        }
    }

    private static void registerLoadedEngines(Object provider) throws Exception {
        Object data;
        if (provider == null || (data = XposedHelpers.getObjectField(provider, PROVIDER_FIELD_DATA)) == null) {
            return;
        }
        synchronized (data) {
            registerScene(XposedHelpers.getObjectField(data, DATA_FIELD_SEARCHBOX_SCENE));
            registerScene(XposedHelpers.getObjectField(data, DATA_FIELD_HOTLIST_SCENE));
        }
    }

    @SuppressWarnings("unchecked")
    private static void registerScene(Object scene) throws Exception {
        if (scene == null) return;
        Map<Object, Object> engineMap = (Map<Object, Object>) XposedHelpers.getObjectField(scene, SCENE_FIELD_ENGINE_MAP);
        List<Object> engines = (List<Object>) XposedHelpers.getObjectField(scene, "b");
        int visibleCount = XposedHelpers.getIntField(scene, SCENE_FIELD_VISIBLE_COUNT);
        Object google = googleEngineItem();
        int googleIndex = indexOfEngine(engines, GOOGLE_ENGINE_NAME);
        if (googleIndex >= 0 && googleIndex < visibleCount
                && engines.get(googleIndex) == google
                && engineMap.get(GOOGLE_ENGINE_NAME) == google) {
            return;
        }
        if (googleIndex >= 0 && googleIndex < visibleCount) {
            engines.set(googleIndex, google);
        } else {
            if (googleIndex >= 0) engines.remove(googleIndex);
            googleIndex = Math.min(Math.max(visibleCount, 0), engines.size());
            engines.add(googleIndex, google);
            XposedHelpers.setIntField(scene, SCENE_FIELD_VISIBLE_COUNT, visibleCount + 1);
        }
        engineMap.put(GOOGLE_ENGINE_NAME, google);
    }

    private static Object googleEngineItem() throws Exception {
        Object item = sGoogleItem;
        if (item == null) {
            synchronized (sGoogleItemLock) {
                if (sGoogleItem == null) {
                    Constructor<?> ctor = Class.forName(ITEM_CLASS, GOOGLE_SHOW_ICON, sHostClassLoader)
                            .getDeclaredConstructor(String.class, String.class, Boolean.TYPE, String.class,
                                    String.class, String.class, String.class, String.class, String.class, String.class);
                    ctor.setAccessible(true);
                    sGoogleItem = ctor.newInstance(GOOGLE_ENGINE_NAME, GOOGLE_CHANNEL, GOOGLE_SHOW_ICON,
                            GOOGLE_SEARCH_URL, null, GOOGLE_DISPLAY_NAME, GOOGLE_DISPLAY_NAME, "Google",
                            GOOGLE_DISPLAY_NAME, GOOGLE_DISPLAY_NAME);
                }
                item = sGoogleItem;
            }
        }
        return item;
    }

    private static int indexOfEngine(List<Object> engines, String engineName) {
        for (int i = 0; i < engines.size(); i++) {
            Object engine = engines.get(i);
            if (engine != null && engineName.equals(XposedHelpers.getObjectField(engine, ITEM_FIELD_NAME))) {
                return i;
            }
        }
        return -1;
    }

    private static void hookEngineDataSetParse(XC_LoadPackage.LoadPackageParam lpp) {
        try {
            Class<?> runnableClass = XposedHelpers.findClass("O1.A", lpp.classLoader);
            XposedHelpers.findAndHookMethod(runnableClass, "run", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!MainHook.isGoogleEngineEnabled()) return;
                    applyGoogleAutoSelect(param.thisObject);
                }
            });
            log("hooked engine-autoselect O1.A.run()");
        } catch (Throwable t) {
            log("hook O1.A.run() failed", t);
        }
    }

    private static void hookEnginePrefsRead(XC_LoadPackage.LoadPackageParam lpp) {
        try {
            Class<?> prefsClass = XposedHelpers.findClass("com.android.quicksearchbox.xiaomi.searchengine.f", lpp.classLoader);
            XposedHelpers.findAndHookMethod(prefsClass, "d", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!MainHook.isGoogleEngineEnabled()) return;
                    try {
                        String cached = (String) XposedHelpers.getObjectField(param.thisObject, "c");
                        if (GOOGLE_ENGINE_NAME.equals(cached)) {
                            param.setResult(GOOGLE_ENGINE_NAME);
                            return;
                        }
                        forcePrefsToGoogle(param.thisObject);
                        XposedHelpers.setObjectField(param.thisObject, "c", GOOGLE_ENGINE_NAME);
                        param.setResult(GOOGLE_ENGINE_NAME);
                        sAutoSelectCount.incrementAndGet();
                    } catch (Throwable t) {
                        log("prefs read fallback", t);
                    }
                }
            });
            log("hooked searchengine.f.d()");
        } catch (Throwable t) {
            log("hook searchengine.f.d() failed", t);
        }
    }

    private static void forcePrefsToGoogle(Object prefsManager) {
        try {
            SharedPreferences prefs = (SharedPreferences) XposedHelpers.getObjectField(prefsManager, "d");
            if (prefs == null) return;
            SharedPreferences.Editor editor = prefs.edit();
            boolean dirty = false;
            if (!GOOGLE_ENGINE_NAME.equals(prefs.getString(PREF_CURRENT_ENGINE, null))) {
                editor.putString(PREF_CURRENT_ENGINE, GOOGLE_ENGINE_NAME);
                dirty = true;
            }
            try {
                if (!prefs.getBoolean(PREF_ENGINE_CLICK_COUNT, false)) {
                    editor.putBoolean(PREF_ENGINE_CLICK_COUNT, true);
                    dirty = true;
                }
            } catch (ClassCastException ignored) {
                // 宿主版本将 engine_click_count 改为数值型时跳过，避免阻断引擎写入
            }
            if (dirty) editor.apply();
            String sceneInfo = prefs.getString(PREF_CLIENT_SCENE_INFO, null);
            if (sceneInfo != null && !sceneInfo.contains("\"" + GOOGLE_ENGINE_NAME + "\"")) {
                prefs.edit().remove(PREF_CLIENT_SCENE_INFO).apply();
            }
        } catch (Throwable t) {
            log("forcePrefsToGoogle failed", t);
        }
    }

    private static void applyGoogleAutoSelect(Object runnable) {
        try {
            Object provider = XposedHelpers.getObjectField(runnable, "c");
            if (provider == null || !ENGINE_PROVIDER_CLASS.equals(provider.getClass().getName())) return;
            Object data = XposedHelpers.getObjectField(provider, PROVIDER_FIELD_DATA);
            if (data == null) return;
            synchronized (data) {
                registerLoadedEngines(provider);
                forceSceneEngines(data, DATA_FIELD_SEARCHBOX_SCENE);
                forceSceneEngines(data, DATA_FIELD_HOTLIST_SCENE);
                forceEngineNameMap(data);
            }
        } catch (Throwable t) {
            log("applyGoogleAutoSelect failed", t);
        }
    }

    @SuppressWarnings("unchecked")
    private static void forceSceneEngines(Object data, String sceneField) {
        try {
            Object scene = XposedHelpers.getObjectField(data, sceneField);
            if (scene == null) return;
            Map<Object, Object> engineMap = (Map<Object, Object>) XposedHelpers.getObjectField(scene, SCENE_FIELD_ENGINE_MAP);
            engineMap.put(GOOGLE_ENGINE_NAME, googleEngineItem());
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    private static void forceEngineNameMap(Object data) {
        try {
            Map<String, Object> nameMap = (Map<String, Object>) XposedHelpers.getObjectField(data, DATA_FIELD_ENGINE_NAME_MAP);
            if (nameMap == null) return;
            for (Map.Entry<String, Object> entry : nameMap.entrySet()) {
                if (!GOOGLE_ENGINE_NAME.equals(entry.getValue())) {
                    entry.setValue(GOOGLE_ENGINE_NAME);
                }
            }
            nameMap.put(GOOGLE_ENGINE_NAME, GOOGLE_ENGINE_NAME);
        } catch (Throwable ignored) {
        }
    }

    private static void hookGoogleSubmission(XC_LoadPackage.LoadPackageParam lpp) {
        try {
            final Class<?> helperClass = XposedHelpers.findClass("com.android.quicksearchbox.xiaomi.searchengine.f", lpp.classLoader);
            Class<?> targetCls = null;
            for (String candidate : new String[]{"V2.p1", "V2.j1"}) {
                try {
                    Class<?> c = lpp.classLoader.loadClass(candidate);
                    c.getDeclaredMethod("c", Context.class, Intent.class, String.class, String.class, HashMap.class);
                    targetCls = c;
                    break;
                } catch (Throwable ignored) {
                }
            }
            if (targetCls == null) {
                log("hook google-submit skipped: no matching c(Context,Intent,String,String,HashMap) in V2.p1/V2.j1");
                return;
            }
            XposedHelpers.findAndHookMethod(targetCls, "c",
                    Context.class, Intent.class, String.class, String.class, HashMap.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!MainHook.isGoogleBrowserEnabled()) return;
                            try {
                                Context context = (Context) param.args[0];
                                Object prefsManager = XposedHelpers.callStaticMethod(helperClass, "b", context);
                                if (!GOOGLE_ENGINE_NAME.equals(XposedHelpers.callMethod(prefsManager, "d"))) return;
                                Uri uri = Uri.parse((String) param.args[2]);
                                if (!"https".equals(uri.getScheme()) || !"www.google.com".equals(uri.getHost())
                                        || !"/search".equals(uri.getPath())) {
                                    return;
                                }
                                Intent view = new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE);
                                if (!(context instanceof Activity)) {
                                    view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                }
                                context.startActivity(view);
                                param.setResult(null);
                            } catch (Throwable t) {
                                log("google-submit fallback", t);
                            }
                        }
                    });
            log("hooked google-submit: " + targetCls.getName());
        } catch (Throwable t) {
            log("hook google-submit failed", t);
        }
    }

    private static void hookSuggestionNetwork(XC_LoadPackage.LoadPackageParam lpp) {
        try {
            XposedHelpers.findAndHookMethod(WebView.class, "setWebViewClient", WebViewClient.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args[0] instanceof WebViewClient) {
                        Class<?> cls = param.args[0].getClass();
                        attachOnce(cls, new Class[]{WebView.class, WebResourceRequest.class}, true);
                        attachOnce(cls, new Class[]{WebView.class, String.class}, false);
                    }
                }
            });
            log("hooked suggestion-net");
        } catch (Throwable t) {
            log("hook suggestion-net failed", t);
        }
    }

    private static void attachOnce(Class<?> cls, Class<?>[] signature, boolean modern) {
        Method declared = findDeclared(cls, "shouldInterceptRequest", signature);
        if (declared == null) return;
        String key = declared.getDeclaringClass().getName() + "#" + signature[1].getSimpleName();
        if (!sHookedSignatures.add(key)) return;
        try {
            XposedBridge.hookMethod(declared, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!MainHook.isBlockH5SuggestEnabled()) return;
                    try {
                        Uri url;
                        Map<String, String> headers;
                        if (modern) {
                            WebResourceRequest req = (WebResourceRequest) param.args[1];
                            url = req.getUrl();
                            headers = req.getRequestHeaders();
                        } else {
                            url = Uri.parse((String) param.args[1]);
                            headers = Collections.emptyMap();
                        }
                        if (!SUGGEST_PATH.equals(url.getPath())) return;
                        param.setResult(emptySuggestionResponse(headers));
                        sBlockedRequests.incrementAndGet();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            sHookedSignatures.remove(key);
        }
    }

    private static Method findDeclared(Class<?> cls, String name, Class<?>[] signature) {
        while (cls != null && cls != Object.class) {
            try {
                return cls.getDeclaredMethod(name, signature);
            } catch (NoSuchMethodException e) {
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static WebResourceResponse emptySuggestionResponse(Map<String, String> headers) {
        String origin = null;
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if ("Origin".equalsIgnoreCase(entry.getKey())) {
                    origin = entry.getValue();
                    break;
                }
            }
        }
        Map<String, String> responseHeaders = new LinkedHashMap<>();
        if (origin != null && !origin.isEmpty()) {
            responseHeaders.put("Access-Control-Allow-Origin", origin);
            responseHeaders.put("Access-Control-Allow-Credentials", "true");
            responseHeaders.put("Vary", "Origin");
        }
        return new WebResourceResponse("application/json", "utf-8", 200, "OK",
                responseHeaders, new ByteArrayInputStream(EMPTY_SUGGESTION_BODY));
    }

    private static void log(String msg) {
        Log.i(TAG, msg);
    }

    private static void log(String msg, Throwable t) {
        Log.w(TAG, msg, t);
    }
}
