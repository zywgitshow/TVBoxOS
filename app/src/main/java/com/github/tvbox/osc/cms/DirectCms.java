package com.github.tvbox.osc.cms;

import android.content.Context;
import android.text.TextUtils;

import androidx.collection.ArrayMap;

import com.github.catvod.crawler.Spider;
import com.github.catvod.net.OkHttp;
import com.github.tvbox.osc.util.MD5;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Response;

/**
 * 通用 CMS 直连 spider：直接对接 /api.php/provide/vod/ 这类采集接口，不需要外置 jar。
 *
 * 注意：本类刻意放在 com.github.tvbox.osc.cms 而不是 com.github.catvod.spider。
 * 后者是所有外置 spider jar 共用的命名空间，而 JarLoader 用的是 parent-first 的
 * DexClassLoader —— App 里存在同名类会盖住 jar 里的类，导致第三方 jar 加载/解壳失败。
 *
 * 两种配置写法都能用：
 * 1) 标准写法：{"key":"xxx","name":"xxx","type":3,"api":"csp_DirectCms","ext":"https://xxx/api.php/provide/vod/"}
 * 2) 简写（ApiConfig 会把 http(s) 开头的 api 路由到这里）：{"type":3,"api":"https://xxx/api.php/provide/vod/"}
 *
 * 返回结构统一为 TVBox 约定的 {"class":[...],"list":[...]}，由 App 现成的
 * AbsSortJson 解析，因此不需要改动任何 UI / ViewModel 代码。
 */
public class DirectCms extends Spider {

    private static final String AC_VIDEOLIST = "videolist";
    private static final String AC_DETAIL = "detail";

    /** 分类表内存缓存时长，避免短时间反复进首页都重复打请求 */
    private static final long CLASS_TTL = 10 * 60 * 1000L;

    /** 精修后的分类表落盘缓存时长：冷启动也直接读本地，不再联网 */
    private static final long PERSIST_TTL = 24 * 60 * 60 * 1000L;

    /** 后台精修时采样的列表页数（每页约 20 条，只影响后台，不影响首屏） */
    private static final int PROBE_PAGES = 3;

    private static final String CACHE_PREFIX = "dcms_cls_";

    /** 首屏两个并发请求的等待上限：分类全表优先，封面列表拿不到就退化成无图推荐位 */
    private static final long HOME_LIST_TIMEOUT = 3000L;
    private static final long HOME_VIDEO_TIMEOUT = 2500L;

    /** 首屏并发池：ac=list 与 ac=videolist 同时发，耗时取两者较慢的那个 */
    private static final ExecutorService HOME_POOL = Executors.newFixedThreadPool(2);

    /** 后台精修线程：全局单线程，绝不参与首屏 */
    private static final ExecutorService REFINE_POOL = Executors.newSingleThreadExecutor();
    private static final Set<String> REFINING = Collections.synchronizedSet(new HashSet<String>());

    private String api = "";
    private String extend = "";
    /** 该站可用的列表 ac（videolist / detail），探测后记住 */
    private String listAc = "";
    private boolean acProbed;
    private volatile ArrayList<JSONObject> classes;
    private volatile long classesTime;
    /** 当前 classes 是否已经是“剔除过空父类”的精修结果 */
    private volatile boolean refined;
    private volatile long refinedTime;

    /** 由 ApiConfig 在路由时显式注入接口地址 */
    public DirectCms api(String url) {
        if (!TextUtils.isEmpty(url)) this.api = url.trim();
        return this;
    }

    @Override
    public void init(Context context, String extend) {
        this.extend = extend == null ? "" : extend;
        // csp_DirectCms 写法：接口地址放在 ext 里
        if (!isUrl(this.api) && isUrl(this.extend)) this.api = this.extend.trim();
    }

    // ------------------------------------------------------------------ 首页

    @Override
    public String homeContent(boolean filter) {
        JSONObject root = new JSONObject();
        try {
            // 首屏并发两个请求：ac=list 拿分类全表，ac=videolist 拿带封面的最新列表。
            // 多数 CMS 的 ac=list 不返回 vod_pic，只用它首页推荐位永远是文字占位块；
            // 两个请求同时发，耗时取较慢的那个，不串行叠加。
            Future<String> listFuture = null;
            Future<String> videoFuture = null;
            try {
                listFuture = HOME_POOL.submit(new Callable<String>() {
                    @Override
                    public String call() throws Exception {
                        return request("list", null, null, null, null, null);
                    }
                });
                videoFuture = HOME_POOL.submit(new Callable<String>() {
                    @Override
                    public String call() throws Exception {
                        return request(AC_VIDEOLIST, null, "1", null, null, null);
                    }
                });
            } catch (Throwable ignored) {
            }
            JSONObject obj = parseObject(await(listFuture, HOME_LIST_TIMEOUT));
            JSONArray classArray = obj == null ? null : obj.optJSONArray("class");
            JSONArray latest;
            if (hasCover(obj == null ? null : obj.optJSONArray("list"))) {
                // 这一站的 ac=list 自带封面，不必再等 videolist，首屏只吃一个往返
                latest = obj.optJSONArray("list");
            } else {
                JSONObject videoObj = parseObject(await(videoFuture, HOME_VIDEO_TIMEOUT));
                latest = latestOf(obj, videoObj);
            }
            JSONArray cls = new JSONArray();
            for (JSONObject one : firstPaintClasses(classArray, latest)) cls.put(one);
            root.put("class", cls);
            root.put("list", latest);
            // 精修分类放后台，算完落盘，下次进首页才用
            scheduleRefine();
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return root.toString();
    }

    /** 等并发请求的结果：超时立刻放弃，绝不让它拖住首屏 */
    private String await(Future<String> future, long timeoutMs) {
        if (future == null) return "";
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            future.cancel(true);
            return "";
        }
    }

    /** 列表里是否已经有封面字段（部分 CMS 的 ac=list 会返回 vod_pic，这种站不用再等第二个请求） */
    private boolean hasCover(JSONArray list) {
        if (list == null || list.length() == 0) return false;
        for (int i = 0; i < list.length() && i < 8; i++) {
            JSONObject one = list.optJSONObject(i);
            if (one != null && !TextUtils.isEmpty(one.optString("vod_pic"))) return true;
        }
        return false;
    }

    /** 推荐位列表：优先用 ac=videolist 的结果（带封面），它没回来再用 ac=list 的 */
    private JSONArray latestOf(JSONObject listObj, JSONObject videoObj) {
        JSONArray fromVideo = videoObj == null ? null : videoObj.optJSONArray("list");
        if (fromVideo != null && fromVideo.length() > 0) return fromVideo;
        JSONArray fromList = listObj == null ? null : listObj.optJSONArray("list");
        return fromList == null ? new JSONArray() : fromList;
    }

    /**
     * 首屏分类表，三级取用，全部零等待：
     * 1. 内存缓存（10 分钟内）
     * 2. 本地落盘缓存（24 小时内，含已剔除空父类的精修结果）
     * 3. 本次请求的 class 全表（缺了才从列表反推）
     */
    private ArrayList<JSONObject> firstPaintClasses(JSONArray rawClass, JSONArray latest) {
        long now = System.currentTimeMillis();
        ArrayList<JSONObject> cached = classes;
        if (cached != null && !cached.isEmpty() && now - classesTime < CLASS_TTL) return cached;
        ArrayList<JSONObject> restored = restore();
        if (restored != null && !restored.isEmpty()) {
            classes = restored;
            classesTime = now;
            return restored;
        }
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        collect(rawClass, map);
        if (map.isEmpty()) collect(latest, map);
        ArrayList<JSONObject> out = toClassList(map);
        if (!out.isEmpty()) {
            classes = out;
            classesTime = now;
        }
        return out;
    }

    /** 后台精修：已有精修结果（24 小时内）就直接跳过 */
    private void scheduleRefine() {
        long now = System.currentTimeMillis();
        if (refined && now - refinedTime < PERSIST_TTL) return;
        if (!REFINING.add(api)) return;
        REFINE_POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    refine();
                } catch (Throwable ignored) {
                } finally {
                    REFINING.remove(api);
                }
            }
        });
    }

    /**
     * 采样列表页，找出「只被当父类、自己从没作为 type_id 出现」的分类，逐个探测，
     * 确认 0 条的从 tab 里剔掉。全部在后台线程完成，慢一点不影响首屏。
     */
    private void refine() {
        ArrayList<JSONObject> base = classes;
        if (base == null || base.isEmpty() || refined) return;
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        for (JSONObject one : base) {
            String id = text(one, "type_id");
            String name = text(one, "type_name");
            if (TextUtils.isEmpty(id) || TextUtils.isEmpty(name)) continue;
            if (!map.containsKey(id)) map.put(id, name);
        }
        if (map.isEmpty()) return;
        ExecutorService pool = Executors.newFixedThreadPool(PROBE_PAGES);
        Probe probe = new Probe();
        try {
            collectProbe(submitPages(pool), probe);
        } catch (Throwable ignored) {
        } finally {
            pool.shutdownNow();
        }
        ArrayList<JSONObject> out = toClassList(dropEmptyParents(map, probe));
        if (out.size() < 2) return;
        classes = out;
        classesTime = System.currentTimeMillis();
        refined = true;
        refinedTime = classesTime;
        persist(out);
    }

    private ArrayList<JSONObject> toClassList(LinkedHashMap<String, String> map) {
        ArrayList<JSONObject> out = new ArrayList<>();
        for (Map.Entry<String, String> entry : map.entrySet()) {
            JSONObject one = new JSONObject();
            try {
                one.put("type_id", entry.getKey());
                one.put("type_name", entry.getValue());
            } catch (Throwable ignored) {
            }
            out.add(one);
        }
        return out;
    }

    private ArrayList<JSONObject> fromArray(JSONArray array) {
        ArrayList<JSONObject> out = new ArrayList<>();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            JSONObject one = array.optJSONObject(i);
            if (one != null) out.add(one);
        }
        return out;
    }

    /** 读落盘的精修分类表，过期或损坏返回 null */
    private ArrayList<JSONObject> restore() {
        try {
            String key = CACHE_PREFIX + MD5.string2MD5(api);
            long time = Hawk.get(key + "_t", 0L);
            if (time <= 0 || System.currentTimeMillis() - time > PERSIST_TTL) return null;
            String json = Hawk.get(key, "");
            if (TextUtils.isEmpty(json)) return null;
            ArrayList<JSONObject> out = fromArray(new JSONArray(json));
            if (out.isEmpty()) return null;
            refined = true;
            refinedTime = time;
            return out;
        } catch (Throwable e) {
            return null;
        }
    }

    private void persist(ArrayList<JSONObject> list) {
        try {
            JSONArray arr = new JSONArray();
            for (JSONObject one : list) arr.put(one);
            String key = CACHE_PREFIX + MD5.string2MD5(api);
            Hawk.put(key, arr.toString());
            Hawk.put(key + "_t", System.currentTimeMillis());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 剔除“只被当父类、自己没有任何视频”的分类。
     *
     * 采样前几页列表，找出「被别人当 type_id_1 引用、自己却从没作为 type_id 出现」的分类，
     * 这些只是归类用的空壳，逐个用 t=分类id 探一次；探不到任何内容才从首页 tab 里去掉。
     * 采样失败或探测失败都按“有内容”处理，宁可多留也不误删。
     */
    private LinkedHashMap<String, String> dropEmptyParents(LinkedHashMap<String, String> all, Probe probe) {
        if (probe == null || probe.parents.isEmpty()) return all;
        List<String> suspects = new ArrayList<>();
        for (String parent : probe.parents) {
            if (all.containsKey(parent) && !probe.self.contains(parent)) suspects.add(parent);
        }
        if (suspects.isEmpty()) return all;
        Set<String> empty = probeEmpty(suspects);
        if (empty.isEmpty()) return all;
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : all.entrySet()) {
            if (!empty.contains(entry.getKey())) result.put(entry.getKey(), entry.getValue());
        }
        return result.size() < 2 ? all : result;
    }

    private static class Probe {
        final Set<String> parents = new HashSet<>();
        final Set<String> self = new HashSet<>();
    }

    /** 把“抓前几页列表”提交到给定线程池，和 ac=list 同时跑 */
    private List<Future<JSONArray>> submitPages(ExecutorService pool) {
        List<Future<JSONArray>> futures = new ArrayList<>();
        for (int pg = 1; pg <= PROBE_PAGES; pg++) {
            final String page = String.valueOf(pg);
            futures.add(pool.submit(new Callable<JSONArray>() {
                @Override
                public JSONArray call() {
                    return listOfPage(page);
                }
            }));
        }
        return futures;
    }

    /** 从采样页里收集“谁当父、谁当子” */
    private void collectProbe(List<Future<JSONArray>> futures, Probe probe) {
        for (Future<JSONArray> future : futures) {
            JSONArray page = null;
            try {
                page = future.get(8, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
            if (page == null) continue;
            for (int i = 0; i < page.length(); i++) {
                JSONObject vod = page.optJSONObject(i);
                if (vod == null) continue;
                String tid = text(vod, "type_id");
                String pid = text(vod, "type_id_1");
                if (!TextUtils.isEmpty(tid)) probe.self.add(tid);
                if (!TextUtils.isEmpty(pid) && !"0".equals(pid)) probe.parents.add(pid);
            }
        }
    }

    /** 并发探测这些分类下到底有没有视频，返回“确认是空的”集合 */
    private Set<String> probeEmpty(List<String> suspects) {
        final Set<String> empty = new HashSet<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(6, suspects.size()));
        List<Future<Boolean>> futures = new ArrayList<>();
        try {
            for (final String tid : suspects) {
                futures.add(pool.submit(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        JSONArray list = tryQuery(AC_VIDEOLIST, tid, "1", null, null);
                        if (list == null || list.length() == 0) {
                            list = tryQuery(AC_DETAIL, tid, "1", null, null);
                        }
                        return list == null || list.length() == 0;
                    }
                }));
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    if (Boolean.TRUE.equals(futures.get(i).get(8, TimeUnit.SECONDS))) empty.add(suspects.get(i));
                } catch (Throwable ignored) {
                    // 探测失败：当作有内容，不剔除
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return empty;
    }

    private JSONArray listOfPage(String pg) {
        JSONArray list = tryQuery(AC_VIDEOLIST, null, pg, null, null);
        if (list == null || list.length() == 0) list = tryQuery(AC_DETAIL, null, pg, null, null);
        return list;
    }

    private void collect(JSONArray array, LinkedHashMap<String, String> map) {
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String id = text(item, "type_id");
            String name = text(item, "type_name");
            if (TextUtils.isEmpty(id) || TextUtils.isEmpty(name)) continue;
            if (!map.containsKey(id)) map.put(id, name);
        }
    }

    // ------------------------------------------------------------ 分类 / 搜索

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        return wrap(fetchList(tid, TextUtils.isEmpty(pg) ? "1" : pg, null, extend));
    }

    @Override
    public String searchContent(String key, boolean quick) {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) {
        return wrap(fetchList(null, TextUtils.isEmpty(pg) ? "1" : pg, key, null));
    }

    // ---------------------------------------------------------------- 详情

    @Override
    public String detailContent(List<String> ids) {
        if (ids == null || ids.isEmpty()) return wrap(null);
        String id = TextUtils.join(",", ids);
        JSONArray list = null;
        try {
            list = parseList(request(AC_DETAIL, null, null, null, id, null));
        } catch (Throwable ignored) {
        }
        if (list == null || list.length() == 0) {
            try {
                list = parseList(request(AC_VIDEOLIST, null, null, null, id, null));
            } catch (Throwable ignored) {
            }
        }
        return wrap(list);
    }

    // ---------------------------------------------------------------- 播放

    /**
     * CMS 的 vod_play_url 本身就是播放直链，这里原样交回给 App 直接播放。
     * type==3 的站点 App 一定会调这个方法，返回空串会导致播放失败。
     */
    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) {
        JSONObject result = new JSONObject();
        try {
            result.put("parse", 0);
            result.put("url", id == null ? "" : id);
            result.put("flag", flag == null ? "" : flag);
            result.put("header", "");
        } catch (Throwable ignored) {
        }
        return result.toString();
    }

    // ------------------------------------------------------------- 内部实现

    /**
     * 列表查询：先用已知可用的 ac，失败（空结果）再换另一种 ac 试一次，成功后记住。
     */
    private JSONArray fetchList(String tid, String pg, String wd, HashMap<String, String> extension) {
        String first = TextUtils.isEmpty(listAc) ? AC_VIDEOLIST : listAc;
        JSONArray list = tryQuery(first, tid, pg, wd, extension);
        if ((list == null || list.length() == 0) && !acProbed) {
            String second = AC_VIDEOLIST.equals(first) ? AC_DETAIL : AC_VIDEOLIST;
            JSONArray retry = tryQuery(second, tid, pg, wd, extension);
            acProbed = true;
            if (retry != null && retry.length() > 0) {
                listAc = second;
                list = retry;
            } else if (list == null) {
                list = retry;
            }
        }
        return list == null ? new JSONArray() : list;
    }

    private JSONArray tryQuery(String ac, String tid, String pg, String wd, HashMap<String, String> extension) {
        try {
            return parseList(request(ac, tid, pg, wd, null, extension));
        } catch (Throwable e) {
            return null;
        }
    }

    private String request(String ac, String t, String pg, String wd, String ids, HashMap<String, String> extension) throws Exception {
        if (TextUtils.isEmpty(api)) throw new IllegalStateException("cms api is empty");
        ArrayMap<String, String> params = new ArrayMap<>();
        params.put("ac", ac);
        if (!TextUtils.isEmpty(t)) params.put("t", t);
        if (!TextUtils.isEmpty(pg)) params.put("pg", pg);
        if (!TextUtils.isEmpty(wd)) params.put("wd", wd);
        if (!TextUtils.isEmpty(ids)) params.put("ids", ids);
        // ext 里放的是接口地址时不再透传；否则按扩展参数透传
        if (!TextUtils.isEmpty(extend) && !isUrl(extend)) params.put("extend", extend);
        if (extension != null) {
            for (Map.Entry<String, String> entry : extension.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (TextUtils.isEmpty(key) || TextUtils.isEmpty(value)) continue;
                if ("extend".equals(key) || "filter".equals(key)) continue;
                params.put(key, value);
            }
        }
        try (Response response = OkHttp.newCall(api, headers(), params).execute()) {
            if (response.body() == null) return "";
            return response.body().string();
        }
    }

    /** 部分 CMS 前面挂了 Cloudflare / 需要浏览器 UA，默认带一个 */
    private static Map<String, String> headers() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36");
        headers.put("Accept", "application/json,text/plain,*/*");
        return headers;
    }

    private JSONArray parseList(String body) {
        JSONObject obj = parseObject(body);
        return obj == null ? null : obj.optJSONArray("list");
    }

    /** 顶层 class 数组（CMS 的完整分类表） */
    private JSONObject parseObject(String body) {
        if (TextUtils.isEmpty(body)) return null;
        String trimmed = body.trim();
        // XML 格式的接口（ac=list 返回 xml 的老站）暂不支持，交给后续版本
        if (!trimmed.startsWith("{")) return null;
        try {
            return new JSONObject(trimmed);
        } catch (Throwable e) {
            return null;
        }
    }

    private String wrap(JSONArray list) {
        JSONObject root = new JSONObject();
        try {
            root.put("list", list == null ? new JSONArray() : list);
        } catch (Throwable ignored) {
        }
        return root.toString();
    }

    private static String text(JSONObject object, String key) {
        String value = object.optString(key, "");
        return "null".equals(value) ? "" : value;
    }

    private static boolean isUrl(String value) {
        return value != null && (value.startsWith("http://") || value.startsWith("https://"));
    }
}
