package com.github.tvbox.osc.ui.dialog;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.recyclerview.widget.DiffUtil;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.api.SiteSpeedTester;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import me.jessyan.autosize.utils.AutoSizeUtils;

/**
 * 首页数据源选择弹窗：选站 + 测速排序 + 隐藏失效站。
 * 首页（菜单键）和设置页「首页站源」共用同一份逻辑，避免两个入口行为分叉。
 */
public class SiteSelectDialog {

    public interface Callback {
        /** 用户选定了某个站（此时还没写进配置，调用方自行 setSourceBean 以便记录旧站） */
        void onSiteSelected(SourceBean site);

        /** 当前首页站被隐藏，内部已自动切到第一个可见站 */
        void onHomeSourceForceChanged(SourceBean fallback);
    }

    private final Context context;
    private final Callback callback;
    private SelectDialog<SourceBean> dialog;
    private TipDialog tipDialog;
    private boolean editMode = false;
    private boolean testing = false;

    public SiteSelectDialog(Context context, Callback callback) {
        this.context = context;
        this.callback = callback;
    }

    public boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    /** 宿主页面是否还能开窗口（测速回调是异步的，回来时页面可能已经关了） */
    private boolean isHostAlive() {
        if (!(context instanceof android.app.Activity)) return true;
        android.app.Activity activity = (android.app.Activity) context;
        if (activity.isFinishing()) return false;
        return android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.JELLY_BEAN_MR1 || !activity.isDestroyed();
    }

    public void dismiss() {
        editMode = false;
        dismissTipDialog();
        if (dialog != null) {
            if (dialog.isShowing()) dialog.dismiss();
        }
    }

    public void show() {
        final List<SourceBean> sites = ApiConfig.get().getSwitchSourceBeanList();
        if (sites.isEmpty()) {
            Toast.makeText(context, "没有可选的数据源", Toast.LENGTH_SHORT).show();
            return;
        }
        int select = sites.indexOf(ApiConfig.get().getHomeSourceBean());
        if (select < 0 || select >= sites.size()) select = 0;
        if (dialog == null) {
            dialog = new SelectDialog<>(context, R.layout.dialog_site_select);
            TvRecyclerView tvRecyclerView = dialog.findViewById(R.id.list);
            // 站点多时按数量分列，与原来一致
            int spanCount = (int) Math.floor(sites.size() / 20.0);
            spanCount = Math.min(spanCount, 2);
            tvRecyclerView.setLayoutManager(new V7GridLayoutManager(dialog.getContext(), spanCount + 1));
            ConstraintLayout clRoot = dialog.findViewById(R.id.cl_root);
            ViewGroup.LayoutParams clp = clRoot.getLayoutParams();
            clp.width = AutoSizeUtils.mm2px(dialog.getContext(), 380 + 200 * spanCount);
            // 编辑态下点"当前选中项"也要走回调，否则当前首页站永远点不到
            dialog.setNotifyOnSameSelect(true);
            dialog.findViewById(R.id.btnSpeed).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    startSpeedTest();
                }
            });
            dialog.findViewById(R.id.btnEdit).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onEditClicked();
                }
            });
        }
        applyModeUi();
        dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<SourceBean>() {
            @Override
            public void click(SourceBean value, int pos) {
                if (editMode) {
                    confirmHideSite(value);
                    return;
                }
                dismiss();
                if (callback != null) callback.onSiteSelected(value);
            }

            @Override
            public String getDisplay(SourceBean val) {
                String name = val.getName();
                int ms = val.getSpeedMs();
                if (ms == SiteSpeedTester.UNSUPPORTED) return name + "   不支持";
                if (ms == SiteSpeedTester.FAIL) return name + "   失败";
                if (ms >= 0) return name + "   " + ms + "ms";
                return name;
            }
        }, new DiffUtil.ItemCallback<SourceBean>() {
            @Override
            public boolean areItemsTheSame(@NonNull SourceBean oldItem, @NonNull SourceBean newItem) {
                return oldItem == newItem;
            }

            @Override
            public boolean areContentsTheSame(@NonNull SourceBean oldItem, @NonNull SourceBean newItem) {
                return oldItem.getKey().equals(newItem.getKey());
            }
        }, sites, select);
        if (!dialog.isShowing()) dialog.show();
    }

    private void applyModeUi() {
        if (dialog == null) return;
        dialog.setTip(editMode ? "按 OK 隐藏该站点，按返回退出" : "请选择首页数据源");
        TextView editBtn = dialog.findViewById(R.id.btnEdit);
        if (editBtn != null) editBtn.setText(editMode ? "恢复全部" : "编辑");
    }

    /** 并发测速当前可见站点，完成后按延迟重排并保存顺序 */
    private void startSpeedTest() {
        if (dialog == null || testing) return;
        testing = true;
        dialog.setTip("测速中…");
        final List<SourceBean> sites = new ArrayList<>(ApiConfig.get().getSwitchSourceBeanList());
        for (SourceBean site : sites) site.setSpeedMs(SiteSpeedTester.UNTESTED);
        SiteSpeedTester.test(sites, new SiteSpeedTester.Listener() {
            @Override
            public void onSiteResult(SourceBean site, int ms) {
                site.setSpeedMs(ms);
            }

            @Override
            public void onFinish() {
                testing = false;
                sortSitesBySpeed(sites);
                // 测速期间用户可能已经退出页面，此时重开会拿已销毁的 Activity 建窗口
                if (isShowing() && isHostAlive()) {
                    dismiss();
                    show();
                }
            }
        });
    }

    /** 快的排前面；测速失败的一律排在所有成功站之后，失败站之间保持原顺序 */
    private void sortSitesBySpeed(List<SourceBean> sites) {
        List<SourceBean> ok = new ArrayList<>();
        List<SourceBean> fail = new ArrayList<>();
        for (SourceBean site : sites) {
            if (site.getSpeedMs() >= 0) ok.add(site);
            else fail.add(site);
        }
        Collections.sort(ok, new Comparator<SourceBean>() {
            @Override
            public int compare(SourceBean a, SourceBean b) {
                return a.getSpeedMs() - b.getSpeedMs();
            }
        });
        List<SourceBean> ordered = new ArrayList<>(ok);
        ordered.addAll(fail);
        ApiConfig.get().saveSiteOrder(ordered);
    }

    /** 第一次点进入隐藏模式，再点一次恢复全部隐藏站点 */
    private void onEditClicked() {
        if (dialog == null) return;
        if (!editMode) {
            editMode = true;
            applyModeUi();
            return;
        }
        ApiConfig.get().restoreHiddenSites();
        editMode = false;
        dismiss();
        show();
        Toast.makeText(context, "已恢复隐藏的站点", Toast.LENGTH_SHORT).show();
    }

    private void confirmHideSite(final SourceBean site) {
        if (site == null) return;
        if (ApiConfig.get().getSwitchSourceBeanList().size() <= 1) {
            Toast.makeText(context, "至少保留一个数据源", Toast.LENGTH_SHORT).show();
            return;
        }
        tipDialog = new TipDialog(context, "隐藏「" + site.getName() + "」？\n隐藏后可点“恢复全部”找回", "取消", "隐藏", new TipDialog.OnListener() {
            @Override
            public void left() {
                // TipDialog 不会自己关，调用方负责
                dismissTipDialog();
            }

            @Override
            public void right() {
                dismissTipDialog();
                hideSiteAndRefresh(site);
            }

            @Override
            public void cancel() {
            }
        });
        tipDialog.show();
    }

    private void dismissTipDialog() {
        if (tipDialog != null && tipDialog.isShowing()) tipDialog.dismiss();
        tipDialog = null;
    }

    private void hideSiteAndRefresh(SourceBean site) {
        boolean wasHome = site.getKey().equals(ApiConfig.get().getHomeSourceBean().getKey());
        ApiConfig.get().hideSite(site);
        SourceBean fallback = null;
        if (wasHome) {
            List<SourceBean> left = ApiConfig.get().getSwitchSourceBeanList();
            if (!left.isEmpty()) {
                fallback = left.get(0);
                ApiConfig.get().setSourceBean(fallback);
            }
        }
        editMode = false;
        dismiss();
        show();
        if (fallback != null && callback != null) callback.onHomeSourceForceChanged(fallback);
    }
}
