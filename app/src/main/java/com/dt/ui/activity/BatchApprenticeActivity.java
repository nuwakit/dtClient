package com.dt.ui.activity;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.dt.R;
import com.dt.batch.BatchApprenticeTask;
import com.dt.contract.ArenaContractApi;
import com.dt.helper.CryptoKeyPrompt;
import com.dt.helper.StatusTipDialog;
import com.dt.manager.AppLogDbHelper;
import com.dt.manager.ApprenticeBookManager;
import com.dt.model.ApprenticeItem;
import com.dt.model.PayerItem;
import com.dt.util.AppExecutors;
import com.dt.util.Web3AndroidUtil;

import org.web3j.protocol.Web3j;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 批量拜师页：门徒清单可查看（实时拜师状态），“开始拜师”逐门徒发 {@code bind(sect,master)}。
 *
 * <p>与批量归集同构（多对一）：上半部分卡是目标主师傅与「待拜师/已拜师」计数，
 * 下半部分明细是每个门徒当前的拜师状态。</p>
 *
 * <p><b>funtang 侧拜师合约函数已接入（{@code masterOf}/{@code bind} 已经本地 keccak + 链上实测）</b>：</p>
 * <ul>
 *   <li>门徒/师傅名单从本地账本读取、可导航、可增删改（走 {@link ApprenticeBookManager}）；</li>
 *   <li>{@link #reload()} 会一次 dial 逐号查 {@code masterOf} 回填真实状态（未拜师/已拜本师/已拜他人）；</li>
 *   <li>点“开始拜师”弹 {@link CryptoKeyPrompt} 验密，后台调 {@link BatchApprenticeTask#execute} 发 bind，
 *   结果弹 {@link StatusTipDialog} 并 reload。</li>
 * </ul>
 */
public class BatchApprenticeActivity extends BaseActivity {

    /** 头部卡（主师傅 + 计数）与明细行共用，position 0 固定为头部 */
    private static final int TYPE_HEADER = 0;
    private static final int TYPE_ITEM = 1;

    private final List<BatchApprenticeTask.Row> rows = new ArrayList<>();
    private ApprenticeAdapter adapter;

    private RecyclerView rvApprentice;
    private View layoutState, pbState, btnConfirm;
    private TextView tvStateTitle, tvStateMsg, btnStateAction;

    private PayerItem master;
    /** 每次 reload 自增，丢弃过期的异步回调 */
    private int loadSeq;
    /** 拜师任务运行中：锁住确认按钮、头部计数位显示「拜师中…」 */
    private boolean running;

    // region 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_batch_apprentice);

        rvApprentice = findViewById(R.id.rv_apprentice);
        layoutState = findViewById(R.id.layout_state);
        pbState = findViewById(R.id.pb_state);
        tvStateTitle = findViewById(R.id.tv_state_title);
        tvStateMsg = findViewById(R.id.tv_state_msg);
        btnStateAction = findViewById(R.id.btn_state_action);
        btnConfirm = findViewById(R.id.btn_confirm);

        adapter = new ApprenticeAdapter();
        rvApprentice.setLayoutManager(new LinearLayoutManager(this));
        rvApprentice.setAdapter(adapter);

        findViewById(R.id.btn_back).setOnClickListener(v -> onBackPressed());
        findViewById(R.id.btn_cancel).setOnClickListener(v -> onBackPressed());
        // 门徒在门徒管理里维护，这里留一个直达入口
        findViewById(R.id.btn_manage_disciple).setOnClickListener(v ->
                startActivity(new Intent(this, DiscipleManageActivity.class)));
        btnConfirm.setOnClickListener(v -> startApprentice());
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 名单与主师傅都可能刚被改过，每次回来都重读
        reload();
    }

    // endregion

    // region 数据装载（只读本地账本，不查链）

    /**
     * 只读库把主师傅与门徒名单铺出来。
     *
     * <p>dtClient 侧无拜师状态读函数，故不做链上查询——各行 masterOfAddr 保持 null，
     * 明细行显示「状态待确认」占位。每次重载自增 {@code loadSeq} 丢弃过期回调。</p>
     */
    private void reload() {
        final int seq = ++loadSeq;
        if (rows.isEmpty()) {
            showLoadingState();
        }
        AppExecutors.get().networkIO().execute(() -> {
            ApprenticeBookManager book = new ApprenticeBookManager(this);
            PayerItem m = book.getMasterMaster();
            final List<BatchApprenticeTask.Row> built = new ArrayList<>();
            // 链上状态现在可读：一次 dial 逐号查 masterOf，回填真实拜师状态（dial 失败则全保持 null 显示「待确认」）
            Web3j web3j = null;
            try { web3j = Web3AndroidUtil.dialAny(); } catch (Exception ignore) { }
            for (ApprenticeItem it : book.loadApprenticeList()) {
                if (!it.enabled) continue;
                BatchApprenticeTask.Row r = new BatchApprenticeTask.Row();
                r.code = it.label();
                r.keyId = it.keyId;
                r.address = it.address;
                r.masterOfAddr = web3j != null
                        ? ArenaContractApi.callMasterOf(web3j, it.address) : null;
                built.add(r);
            }
            if (web3j != null) { try { web3j.shutdown(); } catch (Exception ignore) { } }
            final PayerItem fMaster = m;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || seq != loadSeq) return;
                applyLocal(built, fMaster);
            });
        });
    }

    private void applyLocal(List<BatchApprenticeTask.Row> data, PayerItem m) {
        master = m;
        rows.clear();
        rows.addAll(data);

        if (rows.isEmpty()) {
            showEmptyState();
        } else {
            showContentState();
        }
        adapter.notifyDataSetChanged();
        refreshConfirm();
    }

    // endregion

    // region 状态视图

    private void showLoadingState() {
        layoutState.setVisibility(View.VISIBLE);
        rvApprentice.setVisibility(View.INVISIBLE);
        pbState.setVisibility(View.VISIBLE);
        tvStateTitle.setText(R.string.apprentice_state_loading_title);
        tvStateMsg.setText(R.string.apprentice_state_loading_msg);
        tvStateMsg.setVisibility(View.VISIBLE);
        setStateAction(getString(R.string.btn_cancel), this::finish);
    }

    private void showEmptyState() {
        layoutState.setVisibility(View.VISIBLE);
        rvApprentice.setVisibility(View.INVISIBLE);
        pbState.setVisibility(View.GONE);
        tvStateTitle.setText(R.string.apprentice_state_empty_title);
        tvStateMsg.setText(R.string.apprentice_state_empty_msg);
        tvStateMsg.setVisibility(View.VISIBLE);
        setStateAction(getString(R.string.apprentice_go_disciple),
                () -> startActivity(new Intent(this, DiscipleManageActivity.class)));
    }

    private void showContentState() {
        layoutState.setVisibility(View.GONE);
        rvApprentice.setVisibility(View.VISIBLE);
    }

    private void setStateAction(CharSequence text, Runnable action) {
        if (text == null || text.length() == 0) {
            btnStateAction.setVisibility(View.GONE);
            return;
        }
        btnStateAction.setVisibility(View.VISIBLE);
        btnStateAction.setText(text);
        btnStateAction.setOnClickListener(v -> {
            if (action != null) action.run();
        });
    }

    // endregion

    // region 开始拜师（护栏：不发交易）

    private void startApprentice() {
        // 先给基本的前置校验，避免用户在空清单上困惑
        if (master == null || master.address == null || master.address.isEmpty()) {
            StatusTipDialog.show(this, StatusTipDialog.TONE_WARN, R.drawable.ic_warning_svg,
                    getString(R.string.apprentice_no_master), null,
                    getString(R.string.apprentice_go_master), () ->
                            startActivity(new Intent(this, MasterManageActivity.class)),
                    getString(R.string.btn_cancel), null);
            return;
        }
        if (rows.isEmpty()) {
            Toast.makeText(this, R.string.apprentice_state_empty_title, Toast.LENGTH_LONG).show();
            return;
        }
        // 链上 bind 已接入：验密后后台逐门徒发 bind，用完清零密码，结果弹 StatusTipDialog 并 reload
        CryptoKeyPrompt.show(this, key -> {
            running = true;
            btnConfirm.setAlpha(0.5f);
            btnConfirm.setClickable(false);
            adapter.notifyDataSetChanged();
            final String toAddr = master.address;
            AppExecutors.get().networkIO().execute(() -> {
                BatchApprenticeTask.Result result = null;
                String error = null;
                try {
                    result = BatchApprenticeTask.execute(toAddr, rows, key, msg ->
                            AppLogDbHelper.getInstance(this).insertLog("", "APPRENTICE", msg,
                                    System.currentTimeMillis()));
                } catch (Exception e) {
                    error = Web3AndroidUtil.safeMessage(e);
                } finally {
                    Arrays.fill(key, (char) 0);
                }
                final BatchApprenticeTask.Result fRes = result;
                final String fErr = error;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    running = false;
                    adapter.notifyDataSetChanged();
                    refreshConfirm();
                    if (fErr != null) {
                        StatusTipDialog.show(this, StatusTipDialog.TONE_ERROR, R.drawable.ic_warning_svg,
                                getString(R.string.transfer_fail_title), fErr);
                        return;
                    }
                    String msg = getString(R.string.apprentice_done_fmt,
                            fRes.success, fRes.skipped, fRes.failed);
                    AppLogDbHelper.getInstance(this).insertLog("", "APPRENTICE", msg, System.currentTimeMillis());
                    StatusTipDialog.show(this,
                            fRes.failed > 0 ? StatusTipDialog.TONE_WARN : StatusTipDialog.TONE_SUCCESS,
                            R.drawable.ic_menu_check_svg,
                            getString(R.string.apprentice_result_title), msg,
                            getString(R.string.btn_ok), this::reload, null, null);
                });
            });
        });
    }

    /** 确认按钮可用 = 非运行中 && 有门徒（与归集同款轻量门禁） */
    private void refreshConfirm() {
        boolean ok = !running && !rows.isEmpty();
        btnConfirm.setAlpha(ok ? 1f : 0.5f);
        btnConfirm.setClickable(ok);
    }

    /** 目标师傅是否为同一地址（空/未查到按 false） */
    private static boolean isSameMaster(String cur, String masterAddr) {
        return cur != null && masterAddr != null && !cur.isEmpty()
                && !ArenaContractApi.ZERO_ADDR.equalsIgnoreCase(cur)
                && cur.equalsIgnoreCase(masterAddr);
    }

    /** 未拜师：masterOf 为空、零地址或未查到（null） */
    private static boolean isUnbound(String cur) {
        return cur == null || cur.isEmpty() || ArenaContractApi.ZERO_ADDR.equalsIgnoreCase(cur);
    }

    /** 统计待拜师（pending）与已拜本师（bound）数 */
    private int[] countStates() {
        String mAddr = master == null ? null : master.address;
        int pending = 0, bound = 0;
        for (BatchApprenticeTask.Row r : rows) {
            if (isSameMaster(r.masterOfAddr, mAddr)) bound++;
            else if (isUnbound(r.masterOfAddr)) pending++;
        }
        return new int[]{ pending, bound };
    }

    // endregion

    // region 列表适配器

    private class ApprenticeAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        @Override
        public int getItemViewType(int position) {
            return position == 0 ? TYPE_HEADER : TYPE_ITEM;
        }

        @Override
        public int getItemCount() {
            return rows.size() + 1;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LayoutInflater inflater = LayoutInflater.from(parent.getContext());
            if (viewType == TYPE_HEADER) {
                return new HeaderVH(inflater.inflate(R.layout.item_apprentice_header, parent, false));
            }
            return new RowVH(inflater.inflate(R.layout.item_transfer_row, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (holder instanceof HeaderVH) {
                bindHeader((HeaderVH) holder);
            } else {
                bindRow((RowVH) holder, position - 1);
            }
        }

        private void bindHeader(HeaderVH h) {
            int[] cnt = countStates();
            // 明细计数兼作执行进度位：拜师中优先显示状态
            h.tvDetailCount.setText(running ? getString(R.string.apprentice_running)
                    : getString(R.string.apprentice_detail_count_fmt, rows.size(), cnt[0]));

            if (master == null) {
                h.tvMasterNo.setText(R.string.apprentice_master_unset);
                h.tvMasterAddr.setText("");
            } else {
                h.tvMasterNo.setText(master.label());
                h.tvMasterAddr.setText(shortAddr(master.address));
            }

            h.tvPendingCount.setText(getString(R.string.apprentice_pending_count_fmt, cnt[0]));
            h.tvBoundCount.setText(getString(R.string.apprentice_pending_count_fmt, cnt[1]));

            // 提示：未设置主师傅 > 拜师规则说明
            String tip;
            if (master == null) {
                tip = getString(R.string.apprentice_no_master);
            } else {
                tip = getString(R.string.apprentice_bind_rule);
            }
            h.layoutMasterTip.setVisibility(View.VISIBLE);
            h.tvMasterTip.setText(tip);
        }

        private void bindRow(RowVH h, int index) {
            BatchApprenticeTask.Row r = rows.get(index);
            h.tvSeq.setText(String.valueOf(index + 1));
            h.tvCode.setText(r.code);
            h.tvAddr.setText(shortAddr(r.address));
            String mAddr = master == null ? null : master.address;
            String state;
            if (r.masterOfAddr == null) {
                state = getString(R.string.apprentice_row_state_unknown);
            } else if (isSameMaster(r.masterOfAddr, mAddr)) {
                state = getString(R.string.apprentice_row_state_same);
            } else if (isUnbound(r.masterOfAddr)) {
                state = getString(R.string.apprentice_row_state_unbound);
            } else {
                state = getString(R.string.apprentice_row_state_other);
            }
            h.tvRatio.setText(state);
            h.tvAmount.setText("");
        }

        private String shortAddr(String addr) {
            if (addr == null || addr.isEmpty()) return "";
            return addr.length() > 10
                    ? addr.substring(0, 6) + "..." + addr.substring(addr.length() - 4) : addr;
        }
    }

    /** 头部 ViewHolder：主师傅编号/地址、待拜师/已拜师计数、提示条与明细计数 */
    static class HeaderVH extends RecyclerView.ViewHolder {
        final TextView tvMasterNo, tvMasterAddr, tvPendingCount, tvBoundCount, tvMasterTip, tvDetailCount;
        final View layoutMasterTip;

        HeaderVH(View v) {
            super(v);
            tvMasterNo = v.findViewById(R.id.tv_master_no);
            tvMasterAddr = v.findViewById(R.id.tv_master_addr);
            tvPendingCount = v.findViewById(R.id.tv_pending_count);
            tvBoundCount = v.findViewById(R.id.tv_bound_count);
            tvMasterTip = v.findViewById(R.id.tv_master_tip);
            tvDetailCount = v.findViewById(R.id.tv_detail_count);
            layoutMasterTip = v.findViewById(R.id.layout_master_tip);
        }
    }

    /** 明细行 ViewHolder：序号/编号/地址/拜师状态占位（复用转账行布局） */
    static class RowVH extends RecyclerView.ViewHolder {
        final TextView tvSeq, tvCode, tvRatio, tvAddr, tvAmount;

        RowVH(View v) {
            super(v);
            tvSeq = v.findViewById(R.id.tv_seq);
            tvCode = v.findViewById(R.id.tv_code);
            tvRatio = v.findViewById(R.id.tv_ratio);
            tvAddr = v.findViewById(R.id.tv_addr);
            tvAmount = v.findViewById(R.id.tv_amount);
        }
    }
    // endregion

}
