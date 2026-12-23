package com.dt.ui.activity;

import android.content.Intent;

import com.dt.R;
import com.dt.manager.ApprenticeBookManager;
import com.dt.manager.ReceiverBook;
import com.dt.model.PayerItem;

/**
 * 师傅管理页：维护批量拜师的目标名单，并指定唯一的「主师傅」。
 *
 * <p>与归集接收方管理同构（按地址录入 + 指定主号 + 分组折叠/拖拽/启停），公共骨架见
 * {@link BaseReceiverListActivity}。这里的「主号」是拜师交易的目标地址（bind 的入参），
 * 主号胶囊文案换成「主师傅」。</p>
 *
 * <p>与接收方页的差异：本页多一条「当前主师傅」摘要行（用可选摘要钩子承接）。
 * 行尾「查看」跳到该师傅地址的链上转账列表页——dtClient 暂未实现徒弟汇总统计页
 * （依赖 funtang 侧 {@code masterOf} 读函数，待确认后补），这里先复用转账记录页占位。</p>
 */
public class MasterManageActivity extends BaseReceiverListActivity {

    @Override
    protected int getContentLayout() {
        return R.layout.activity_master_manage;
    }

    @Override
    protected int getRecyclerId() {
        return R.id.rv_master;
    }

    @Override
    protected int getMasterPillText() {
        return R.string.master_pill;
    }

    @Override
    protected ReceiverBook createBook() {
        return new ApprenticeBookManager(this);
    }

    @Override
    protected DialogIds dialogIds() {
        return new DialogIds(
                R.layout.dialog_master_edit,
                R.id.layout_set_master,
                R.id.et_master_address,
                R.id.et_master_code,
                R.id.sp_master_group,
                R.id.cb_set_master,
                R.id.tv_master_err,
                R.id.btn_mst_cancel,
                R.id.btn_mst_save);
    }

    @Override
    protected void onRowQuery(PayerItem item) {
        // 徒弟汇总统计页依赖 funtang masterOf 读函数（未确认），暂以转账记录页占位
        Intent intent = new Intent(this, TransferListActivity.class);
        intent.putExtra(TransferListActivity.EXTRA_ADDRESS, item.address);
        intent.putExtra(TransferListActivity.EXTRA_LABEL, item.label());
        startActivity(intent);
    }

    // region 主师傅摘要行（本页独有）

    @Override
    protected int getSummaryViewId() {
        return R.id.tv_master_summary;
    }

    @Override
    protected PayerItem loadSummaryMaster() {
        return ((ApprenticeBookManager) book).getMasterMaster();
    }

    @Override
    protected String formatSummary(PayerItem master) {
        return master == null
                ? getString(R.string.master_current_summary_none)
                : getString(R.string.master_current_summary_fmt,
                        master.customCode == null || master.customCode.isEmpty()
                                ? "?" : master.customCode,
                        shortAddr(master.address));
    }

    // endregion

    @Override
    protected int strDeleteTitle() { return R.string.master_delete_title; }

    @Override
    protected int strDeleteMsgFmt() { return R.string.master_delete_msg_fmt; }

    @Override
    protected int strMasterClearedToast() { return R.string.master_cleared_on_delete; }

    @Override
    protected int strAddTitle() { return R.string.master_add_title; }

    @Override
    protected int strEditTitle() { return R.string.master_edit_title; }

    @Override
    protected int strSetMasterDoneToast() { return R.string.master_set_master_done; }
}
