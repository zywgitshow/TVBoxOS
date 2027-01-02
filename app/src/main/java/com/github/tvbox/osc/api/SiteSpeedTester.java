package com.github.tvbox.osc.api;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.github.catvod.net.OkHttp;
import com.github.tvbox.osc.bean.SourceBean;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 首页数据源测速：并发请求每个站的采集入口，取完整往返耗时（不是首字节，
 * 因为拿到响应头不代表分类数据能出）。单站 2 秒超时，失败统一记为 FAIL。
 */
public class SiteSpeedTester {

    public static final int FAIL = -2;
    private static final long TIMEOUT_MS = 2000L;

    public interface Listener {
        /** 单站结果：毫秒数，FAIL 表示请求失败/超时/不支持测速（主线程回调） */
        void onSiteResult(SourceBean site, int ms);

        /** 全部测完（主线程回调） */
        void onFinish();
    }

    public static void test(final List<SourceBean> sites, final Listener listener) {
        if (sites == null || sites.isEmpty() || listener == null) return;
        final Handler main = new Handler(Looper.getMainLooper());
        final AtomicInteger pending = new AtomicInteger(sites.size());
        for (final SourceBean site : sites) {
            final String url = testUrl(site);
            if (url == null) {
                finishOne(main, listener, pending, site, FAIL);
                continue;
            }
            final long start = System.currentTimeMillis();
            Request request;
            try {
                request = new Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
                        .header("Accept", "application/json,text/plain,*/*")
                        .build();
            } catch (Exception e) {
                finishOne(main, listener, pending, site, FAIL);
                continue;
            }
            try {
                OkHttp.client(TIMEOUT_MS).newCall(request).enqueue(new Callback() {
                    @Override
                    public void onFailure(Call call, IOException e) {
                        finishOne(main, listener, pending, site, FAIL);
                    }

                    @Override
                    public void onResponse(Call call, Response response) {
                        int cost = (int) (System.currentTimeMillis() - start);
                        try {
                            if (response.body() != null) response.body().string();
                        } catch (Exception ignored) {
                        } finally {
                            response.close();
                        }
                        finishOne(main, listener, pending, site, response.isSuccessful() ? cost : FAIL);
                    }
                });
            } catch (Exception e) {
                finishOne(main, listener, pending, site, FAIL);
            }
        }
    }

    /** 组装测速地址：直连 CMS 站测的是首页真正用的 ac=list，其它站直接打配置地址 */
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
