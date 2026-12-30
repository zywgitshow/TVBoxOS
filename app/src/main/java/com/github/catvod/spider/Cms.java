package com.github.catvod.spider;

import android.content.Context;
import android.text.TextUtils;

import androidx.collection.ArrayMap;

import com.github.catvod.crawler.Spider;
import com.github.catvod.net.OkHttp;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Response;

/**
 * 通用 CMS 直连 spider：直接对接 /api.php/provide/vod/ 这类采集接口，不需要外置 jar。
 *
 * 两种配置写法都能用：
 * 1) 标准写法：{"key":"xxx","name":"xxx","type":3,"api":"csp_Cms","ext":"https://xxx/api.php/provide/vod/"}
 * 2) 简写（ApiConfig 会把 http(s) 开头的 api 路由到这里）：{"type":3,"api":"https://xxx/api.php/provide/vod/"}
 *
 * 返回结构统一为 TVBox 约定的 {"class":[...],"list":[...]}，由 App 现成的
 * AbsSortJson 解析，因此不需要改动任何 UI / ViewModel 代码。
 */
public class Cms extends Spider {

    private static final String AC_VIDEOLIST = "videolist";
    private static final String AC_DETAIL = "detail";

    /** 分类表缓存时长，避免每次进首页都多打一次请求 */
    private static final long CLASS_TTL = 10 * 60 * 1000L;

    private String api = "";
    private String extend = "";
    /** 该站可用的列表 ac（videolist / detail），探测后记住 */
    private String listAc = "";
    private boolean acProbed;
    private ArrayList<JSONObject> classes;
    private long classesTime;

    /** 由 ApiConfig 在路由时显式注入接口地址 */
    public Cms api(String url) {
        if (!TextUtils.isEmpty(url)) this.api = url.trim();
        return this;
    }

    @Override
    public void init(Context context, String extend) {
        this.extend = extend == null ? "" : extend;
        // csp_Cms 写法：接口地址放在 ext 里
        if (!isUrl(this.api) && isUrl(this.extend)) this.api = this.extend.trim();
    }

    // ------------------------------------------------------------------ 首页

    @Override
    public String homeContent(boolean filter) {
        JSONObject root = new JSONObject();
        try {
            JSONArray latest = fetchList(null, "1", null, null);
            JSONArray classArray = new JSONArray();
            for (JSONObject one : categories(latest)) classArray.put(one);
            root.put("class", classArray);
            root.put("list", latest == null ? new JSONArray() : latest);
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return root.toString();
    }

    /**
     * 分类表来源：
     * 1. 优先 ac=list —— 标准 CMS 会把分类放在 list 里（元素只有 type_id / type_name）
     * 2. 拿不到就用首页视频列表里每条自带的 type_id / type_name 反推（很多站 ac=list 返回的其实是视频）
     */
    private ArrayList<JSONObject> categories(JSONArray latest) {
        if (classes != null && System.currentTimeMillis() - classesTime < CLASS_TTL) return classes;
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        try {
            collect(parseList(request("list", null, null, null, null, null)), map, true);
        } catch (Throwable ignored) {
        }
        if (map.isEmpty()) collect(latest, map, false);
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
        classes = out;
        classesTime = System.currentTimeMillis();
        return out;
    }

    private void collect(JSONArray array, LinkedHashMap<String, String> map, boolean onlyPure) {
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String id = text(item, "type_id");
            String name = text(item, "type_name");
            if (TextUtils.isEmpty(id) || TextUtils.isEmpty(name)) continue;
            // 分类表里不该夹带视频，遇到 vod_name 说明这个 ac 返回的是视频列表
            if (onlyPure && !TextUtils.isEmpty(text(item, "vod_name"))) continue;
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
        if (TextUtils.isEmpty(body)) return null;
        String trimmed = body.trim();
        // XML 格式的接口（ac=list 返回 xml 的老站）暂不支持，交给后续版本
        if (!trimmed.startsWith("{")) return null;
        try {
            return new JSONObject(trimmed).optJSONArray("list");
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
