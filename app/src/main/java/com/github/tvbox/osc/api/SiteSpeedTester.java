package com.github.tvbox.osc.api;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.github.catvod.net.OkHttp;
import com.github.tvbox.osc.bean.SourceBean;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Request;
import okhttp3.Response;

/**
 * 首页数据源测速：请求每个站的采集入口，取完整往返耗时（不是首字节，
 * 因为拿到响应头不代表分类数据能出）。
 *
 * 单站 2 秒超时；同时最多 8 个请求在飞，避免几十个站一起抢带宽把延迟互相拖高——
 * 那样测出来的排序反而是错的。jar spider 站（csp_ 开头）没有可直接请求的地址，
 * 记为 UNSUPPORTED 而不是 FAIL，不能算它「失败」。
 */
public class SiteSpeedTester {

    /** 请求失败或超时 */
    public static final int FAIL = -2;
    /** 该站没有可直接请求的 http 地址，这条测速途径衡量不了 */
    public static final int UNSUPPORTED = -3;
    /** 未测 */
    public static final int UNTESTED = -1;

    private static final long TIMEOUT_MS = 2000L;
    private static final int MAX_PARALLEL = 8;

    public interface Listener {
        /** 单站结果（主线程回调）：>=0 毫秒数，或 FAIL / UNSUPPORTED */
        void onSiteResult(SourceBean site, int ms);

        /** 全部测完（主线程回调） */
        void onFinish();
    }

    public static void test(final List<SourceBean> sites, final Listener listener) {
        if (sites == null || sites.isEmpty() || listener == null) return;
        final Handler main = new Handler(Looper.getMainLooper());
        final AtomicInteger pending = new AtomicInteger(sites.size());

        int parallel = Math.max(1, Math.min(MAX_PARALLEL, sites.size()));
        final ExecutorService pool = Executors.newFixedThreadPool(parallel);
        for (final SourceBean site : sites) {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    finishOne(main, listener, pending, site, measure(site));
                }
            });
        }
        pool.shutdown();
    }

    /** 同步测一个站，返回毫秒数或 FAIL / UNSUPPORTED */
    private static int measure(SourceBean site) {
        String url = testUrl(site);
        if (url == null) return UNSUPPORTED;
        Request request;
        try {
            request = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
                    .header("Accept", "application/json,text/plain,*/*")
                    .build();
        } catch (Exception e) {
            return FAIL;
        }
        long start = System.currentTimeMillis();
        Response response = null;
        try {
            response = OkHttp.client(TIMEOUT_MS).newCall(request).execute();
            int cost = (int) (System.currentTimeMillis() - start);
            if (response.body() != null) response.body().string();
            return response.isSuccessful() ? cost : FAIL;
        } catch (Exception e) {
            return FAIL;
        } finally {
            if (response != null) response.close();
        }
    }

    /** 组装测速地址：直连 CMS 站测首页真正用的 ac=list，其它站直接打配置地址 */
    private static String testUrl(SourceBean site) {
        if (site == null) return null;
        String api = site.getApi();
        if (TextUtils.isEmpty(api) || !api.startsWith("http")) return null;
        if (site.getType() == 3) {
            return api + (api.contains("?") ? "&" : "?") + "ac=list";
        }
        return api;
    }

    private static void finishOne(final Handler main, final Listener listener,
                                  final AtomicInteger pending, final SourceBean site, final int ms) {
        main.post(new Runnable() {
            @Override
            public void run() {
                listener.onSiteResult(site, ms);
                if (pending.decrementAndGet() == 0) listener.onFinish();
            }
        });
    }
}
