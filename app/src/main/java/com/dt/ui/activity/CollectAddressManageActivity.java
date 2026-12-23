package com.dt.ui.activity;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.dt.R;
import com.dt.manager.CollectBookManager;
import com.dt.manager.ReceiverBook;
import com.dt.model.PayerItem;
import com.dt.util.AppExecutors;

/**
 * 归集接收方管理页：维护批量归集的收款名单，并指定唯一的「主接收方」。
 *
 * <p>与支付方管理的收钱/出钱方向相反，这里的「主号」才是资金归集的目标账户，
 * 因此列表复用 {@code PayerAdapter}，只把主号胶囊文案换成「主接收方」；
 * 分组/拖拽/批量启停/增删改弹窗等骨架见 {@link BaseReceiverListActivity}。</p>
 *
 * <p>右上角齿轮不改密码（接收方没有私钥），而是设置归集阈值：
 * 支付方 FT 余额超过该值的部分才会被归集。阈值本身是系统配置项
 * （{@code FuntangConfig.collectThreshold}），这里只是它的另一个入口，
 * 与「系统配置 → 批量充值/归集」共用同一个持久化值。</p>
 */
public class CollectAddressManageActivity extends BaseReceiverListActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 齿轮 = 归集阈值设置（接收方没有私钥，不需要改密入口）
        findViewById(R.id.btn_threshold_config).setOnClickListener(v -> showThresholdDialog());
    }

    // region 骨架钩子

    @Override
    protected int getContentLayout() {
        return R.layout.activity_collect_address_manage;
    }

    @Override
    protected int getRecyclerId() {
        return R.id.rv_address;
    }

    @Override
    protected int getMasterPillText() {
        return R.string.collect_receiver_pill;
    }

    @Override
    protected ReceiverBook createBook() {
        return new CollectBookManager(this);
    }

    @Override
    protected DialogIds dialogIds() {
        return new DialogIds(R.layout.dialog_collect_address_edit,
                R.id.layout_master, R.id.et_address, R.id.et_custom_code, R.id.sp_group_no,
                R.id.cb_master, R.id.tv_error, R.id.btn_cancel, R.id.btn_save);
    }

    @Override
    protected void onRowQuery(PayerItem item) {
        Intent intent = new Intent(this, TransferListActivity.class);
        intent.putExtra(TransferListActivity.EXTRA_ADDRESS, item.address);
        intent.putExtra(TransferListActivity.EXTRA_LABEL, item.label());
        startActivity(intent);
    }

    @Override
    protected int strDeleteTitle() { return R.string.collect_addr_delete_title; }

    @Override
    protected int strDeleteMsgFmt() { return R.string.collect_addr_delete_msg_fmt; }

    @Override
    protected int strMasterClearedToast() { return R.string.collect_master_cleared_on_delete; }

    @Override
    protected int strAddTitle() { return R.string.collect_add_title; }

    @Override
    protected int strEditTitle() { return R.string.collect_edit_title; }

    @Override
    protected int strSetMasterDoneToast() { return R.string.collect_set_master_done; }

    /** 摘要行位置与转账页的比例汇总行一致，只是内容换成阈值说明 */
    @Override
    protected int getSummaryViewId() {
        return R.id.tv_threshold_summary;
    }

    /** 摘要文案只看阈值：主接收方由列表里的胶囊标出，不在这行重复 */
    @Override
    protected String formatSummary(PayerItem master) {
        String threshold = ((CollectBookManager) book).getThreshold();
        return getString(R.string.collect_summary_line_fmt, threshold);
    }

    // endregion

    // region 归集阈值

    /** 阈值设置弹窗：直接回显当前值，保存前用同款归一化，非法输入落回默认 100 */
    private void showThresholdDialog() {
        View view = LayoutInflater.from(this).inflate(R.layout.dialog_collect_threshold, null);
        EditText etThreshold = view.findViewById(R.id.et_threshold);
        TextView tvError = view.findViewById(R.id.tv_error);

        etThreshold.setText(book == null ? CollectBookManager.DEFAULT_THRESHOLD
                : ((CollectBookManager) book).getThreshold());

        androidx.appcompat.app.AlertDialog dialog =
                new androidx.appcompat.app.AlertDialog.Builder(this, R.style.AppDialog)
                        .setView(view)
                        .create();
        dialog.show();

        view.findViewById(R.id.btn_cancel).setOnClickListener(v -> dialog.dismiss());
        view.findViewById(R.id.btn_save).setOnClickListener(v -> {
            String raw = etThreshold.getText().toString().trim();
            if (raw.isEmpty()) {
                tvError.setVisibility(View.VISIBLE);
                tvError.setText(R.string.collect_threshold_err_empty);
                return;
            }
            final String normalized = CollectBookManager.normalizeThreshold(raw);
            AppExecutors.get().networkIO().execute(() -> {
                ((CollectBookManager) book).setThreshold(normalized);
                runOnUiThread(() -> {
                    Toast.makeText(this, R.string.collect_threshold_saved, Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                    loadData();   // 摘要行跟着新阈值刷新
                });
            });
        });
    }

    // endregion
}
