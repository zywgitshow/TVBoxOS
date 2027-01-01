package com.github.tvbox.osc.ui.adapter;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.MovieSort;

import java.util.ArrayList;

/**
 * @author pj567
 * @date :2020/12/21
 * @description:
 */
public class SortAdapter extends BaseQuickAdapter<MovieSort.SortData, BaseViewHolder> {
    private int selectedPos = -1;

    public SortAdapter() {
        super(R.layout.item_home_sort, new ArrayList<>());
    }

    /**
     * 当前所属分类（不是焦点所在项）。只记录状态、不刷新列表，
     * 避免 notifyDataSetChanged 打断电视端的焦点与缩放动画；已绑定的项由调用方就地切换标记。
     */
    public void setSelectedPos(int pos) {
        selectedPos = pos;
    }

    public int getSelectedPos() {
        return selectedPos;
    }

    @Override
    protected void convert(BaseViewHolder helper, MovieSort.SortData item) {
        helper.setText(R.id.tvTitle, item.name);
        helper.setVisible(R.id.vIndicator, selectedPos == helper.getLayoutPosition());
    }
}