package com.dt.ui.activity;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.dt.R;
import com.dt.batch.BatchClaimVestingTask;
import com.dt.batch.BatchForgeTask;
import com.dt.contract.ForgeContractApi;
import com.dt.contract.TokenContractApi;
import com.dt.contract.VestingContractApi;
import com.dt.helper.CryptoKeyPrompt;
import com.dt.manager.AppGlobal;
import com.dt.manager.AppLogDbHelper;
import com.dt.manager.KeyStoreManager;
import com.dt.model.FuntangConfig;
import com.dt.model.KeyListItem;
import com.dt.task.TaskLogCallback;
import com.dt.util.AppExecutors;
import com.dt.util.Web3AndroidUtil;

import org.web3j.protocol.Web3j;

import java.math.BigInteger;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 共建管理页（菜单「系统配置」上方入口）：两期进度汇总 + 账号共建明细 + 批量共建/批量领取释放。
 *
 * <p>口径（凌烟阁决·共建卷，与官网 funtang.gg 对齐）：</p>
 * <ul>
 *   <li>出资扣 fLGNS：一期额度 300 万（180 天）、二期额度 1000 万（200 天），
 *   1 fLGNS = 5 FT 份额，第 20 天起按秒释放；</li>
 *   <li>行数据来自两处链上只读：共建合约的 {@code firstContributionOf/secondContributionOf}
 *   （一期/二期出资，fLGNS）与 Vesting 合约的 {@code getTotalAmount/getClaimed/getClaimable}
 *   （份额/已领/可领，FT）；</li>
 *   <li>页头汇总卡的额度/已募/剩余/人数来自任意一个有效地址的 {@code forgeStatus}——
 *   这些字段与地址无关，只查一次。</li>
 * </ul>
 *
 * <p>任务链路与主界面同构：份数/确认弹窗 → {@link CryptoKeyPrompt} 验密 →
 * {@link BatchForgeTask}/{@link BatchClaimVestingTask} 后台线程执行；
 * 跨页互斥用 {@link AppGlobal#acquireTask()} 双层门（先 {@code isTaskBusy} 判、再抢占），
 * 验密弹窗取消时释放闸门。停止语义：当前账号处理完就停，已上链的交易不回滚。</p>
 *
 * <p>数据加载两阶段：先读本地启用账号把行铺出来，再逐号回填链上快照（查一条刷一条），
 * 全局汇总卡在最后一批回填时一起更新。</p>
 */
public class ForgeManageActivity extends BaseActivity implements TaskLogCallback {

    /** 任务类型标记：批量共建 */
    private static final String TYPE_FORGE = "FORGE";
    /** 任务类型标记：批量领取共建释放 */
    private static final String TYPE_CLAIM_VESTING = "CLAIM_VESTING";

    /** 批量共建按钮原始底色（蓝，与主界面入场按钮一致） */
    private static final int COLOR_FORGE_BLUE = 0xFF1976D2;
    /** 批量领取按钮原始底色（绿，与主界面领取按钮一致） */
    private static final int COLOR_CLAIM_GREEN = 0xFF388E3C;

    /** 元数据实例（构造注入；本页读账号清单用元数据，解密走会话实例） */
    private KeyStoreManager metaManager;

    /** 账号行（启用账号 + 各自的链上快照） */
    private final List<RowState> rows = new ArrayList<>();
    private ForgeAdapter adapter;

    private TextView tvCardFirstRaised, tvCardFirstLeft;
    private TextView tvCardSecondRaised, tvCardSecondLeft;
    private TextView tvContributors;
    private TextView tvProgress, tvLog;
    private ScrollView scrollLog;
    private View btnForge, btnClaim;
    private TextView tvBtnForge, tvBtnClaim;

    /** 本页任务运行中；页面销毁后置 false，后台线程收尾自行放弃 UI */
    private volatile boolean running;
    /** 运行中任务的类型（TYPE_FORGE / TYPE_CLAIM_VESTING）；空闲为 null */
    private String runningType;
    /** 已请求停止（按钮转「停止中」并置灰） */
    private boolean stopRequested;
    /** 是否抢到跨页任务闸门；收尾只释放自己抢到的那把 */
    private boolean taskGateOwned;
    /** 数据加载代次：旧查询的 UI 回调凭它作废，避免把新数据盖回去 */
    private int loadSeq;

    // region 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_forge_manage);
        metaManager = new KeyStoreManager(this);

        tvCardFirstRaised = findViewById(R.id.tv_card_first_raised);
        tvCardFirstLeft = findViewById(R.id.tv_card_first_left);
        tvCardSecondRaised = findViewById(R.id.tv_card_second_raised);
        tvCardSecondLeft = findViewById(R.id.tv_card_second_left);
        tvContributors = findViewById(R.id.tv_contributors);
        tvProgress = findViewById(R.id.tv_progress);
        tvLog = findViewById(R.id.tv_log);
        scrollLog = findViewById(R.id.scroll_log);
        btnForge = findViewById(R.id.btn_forge);
        btnClaim = findViewById(R.id.btn_claim);
        tvBtnForge = findViewById(R.id.tv_btn_forge_label);
        tvBtnClaim = findViewById(R.id.tv_btn_claim_label);

        adapter = new ForgeAdapter();
        RecyclerView rv = findViewById(R.id.rv_forge_list);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setAdapter(adapter);

        findViewById(R.id.btn_back).setOnClickListener(v -> onBackPressed());
        btnForge.setOnClickListener(v -> onForgeButtonClick());
        btnClaim.setOnClickListener(v -> onClaimButtonClick());

        startLocalThenQuery();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 任务线程照跑：收尾回调里只放闸门、不动 View（isFinishing 门挡着）
        running = false;
    }

    // endregion

    // region 账号装载与链上查询

    /**
     * 两阶段加载：先读库把启用账号行铺出来（行值全是「同步中」占位），
     * 再逐号回填链上快照。账上没数据但行先出来，用户不用等 RPC 才有界面。
     */
    private void startLocalThenQuery() {
        AppExecutors.get().networkIO().execute(() -> {
            List<KeyListItem> enabled = new ArrayList<>();
            try {
                // 读清单只是元数据：会话过期也要能先把行铺出来
                for (KeyStoreManager.KeyEntry e : metaManager.loadKeyEntryList()) {
                    if (!e.enabled) continue;
                    KeyListItem item = new KeyListItem();
                    item.keyId = e.id;
                    item.displayNo = String.format(Locale.getDefault(), "%03d", e.id);
                    item.cipherText = e.cipherText;
                    item.address = e.address;
                    item.isUsable = true;
                    item.isChecked = true;
                    item.customCode = e.customCode;
                    item.groupNo = e.groupNo;
                    item.enabled = true;
                    enabled.add(item);
                }
            } catch (Exception ignore) {
                // 会话锁定 / 读库失败：下面按「无启用账号」提示
            }
            final List<KeyListItem> fEnabled = enabled;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (fEnabled.isEmpty()) {
                    Toast.makeText(this, R.string.forge_manage_no_account, Toast.LENGTH_LONG).show();
                    finish();
                    return;
                }
                rows.clear();
                for (KeyListItem item : fEnabled) rows.add(new RowState(item));
                adapter.notifyDataSetChanged();
                startQuery();
            });
        });
    }

    /** 逐号查共建快照，查一条回填一条；全局汇总卡随最后一批一起更新 */
    private void startQuery() {
        final int seq = ++loadSeq;
        AppExecutors.get().networkIO().execute(() -> {
            Web3j web3j = null;
            try {
                web3j = Web3AndroidUtil.dialAny();

                // ① 全局汇总：额度/已募/剩余/人数与地址无关，用任意一个有效地址查一次即可
                String probeAddr = firstValidAddress();
                ForgeContractApi.ForgeStatus global = null;
                if (probeAddr != null) {
                    try {
                        global = ForgeContractApi.callForgeStatus(web3j, probeAddr);
                    } catch (Exception ignore) {
                        // 查不到就整卡占位，不拖垮行级回填
                    }
                }

                // ② 逐号共建释放快照（只读容错：单项失败按 0，不抛异常）
                final int total = rows.size();
                int done = 0;
                for (RowState row : rows) {
                    if (row.item.address == null || row.item.address.isEmpty()) {
                        row.snap = null;
                    } else {
                        row.snap = VestingContractApi.fetchSnapshot(web3j, row.item.address);
                    }
                    row.queried = true;
                    done++;
                    final int fDone = done;
                    runOnUiThread(() -> {
                        if (seq != loadSeq || isFinishing()) return;
                        tvProgress.setText(fDone + "/" + total);
                        adapter.notifyDataSetChanged();
                    });
                }

                final ForgeContractApi.ForgeStatus fGlobal = global;
                runOnUiThread(() -> {
                    if (seq != loadSeq || isFinishing()) return;
                    tvProgress.setText("");
                    refreshSummaryCards(fGlobal);
                    adapter.notifyDataSetChanged();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (seq != loadSeq || isFinishing()) return;
                    tvProgress.setText("");
                    refreshSummaryCards(null);
                    adapter.notifyDataSetChanged();
                });
            } finally {
                if (web3j != null) {
                    try { web3j.shutdown(); } catch (Exception ignore) { }
                }
            }
        });
    }

    /** 首个带地址的行，作为全局 forgeStatus 的探针地址 */
    private String firstValidAddress() {
        for (RowState row : rows) {
            if (row.item.address != null && !row.item.address.isEmpty()) return row.item.address;
        }
        return null;
    }

    /**
     * 两期进度汇总卡回填。forgeStatus 只给「累计已募」，一期已募按
     * {@code min(累计, 一期额度)}、二期已募按超出部分夹到二期额度内推导——
     * 与「一期先满再开二期」的轮次规则一致；一期满额前二期恒为 0。
     */
    private void refreshSummaryCards(ForgeContractApi.ForgeStatus st) {
        if (st == null) {
            tvCardFirstRaised.setText(R.string.common_placeholder);
            tvCardFirstLeft.setText(R.string.common_placeholder);
            tvCardSecondRaised.setText(R.string.common_placeholder);
            tvCardSecondLeft.setText(R.string.common_placeholder);
            tvContributors.setText(R.string.common_placeholder);
            return;
        }
        BigInteger total = st.totalFLGNS;
        BigInteger firstQuota = st.firstRoundFLGNS;
        BigInteger secondQuota = st.secondRoundFLGNS;
        BigInteger raised1 = total.min(firstQuota);
        BigInteger left1 = firstQuota.subtract(raised1).max(BigInteger.ZERO);
        BigInteger raised2 = total.subtract(firstQuota).max(BigInteger.ZERO).min(secondQuota);
        BigInteger left2 = secondQuota.subtract(raised2).max(BigInteger.ZERO);
        tvCardFirstRaised.setText(getString(R.string.forge_manage_raised_fmt,
                TokenContractApi.fmtToken(raised1)));
        tvCardFirstLeft.setText(getString(R.string.forge_manage_left_fmt,
                TokenContractApi.fmtToken(left1)));
        tvCardSecondRaised.setText(getString(R.string.forge_manage_raised_fmt,
                TokenContractApi.fmtToken(raised2)));
        tvCardSecondLeft.setText(getString(R.string.forge_manage_left_fmt,
                TokenContractApi.fmtToken(left2)));
        tvContributors.setText(getString(R.string.forge_manage_contributors_fmt,
                st.contributorCount.toString()));
    }

    // endregion

    // region 按钮点击与任务启停

    /** 批量共建按钮：空闲时开份数弹窗，运行中转为停止请求（只有本任务的活动按钮可点进来） */
    private void onForgeButtonClick() {
        if (running) {
            requestStop();
            return;
        }
        if (buildKeyItemsSnapshot().isEmpty()) {
            Toast.makeText(this, R.string.forge_manage_no_account, Toast.LENGTH_LONG).show();
            return;
        }
        showForgeUnitsDialog();
    }

    /** 批量领取释放按钮：空闲时开确认弹窗，运行中转为停止请求 */
    private void onClaimButtonClick() {
        if (running) {
            requestStop();
            return;
        }
        if (buildKeyItemsSnapshot().isEmpty()) {
            Toast.makeText(this, R.string.forge_manage_no_account, Toast.LENGTH_LONG).show();
            return;
        }
        showClaimConfirmDialog();
    }

    /**
     * 任务启动统一入口：双层闸门（先 isTaskBusy 判、再 acquireTask 抢占）→ 验密弹窗 →
     * 后台线程跑任务 → 收尾统一 finishTask。验密期间闸门占住，取消时释放，
     * 避免其它入口在密码框期间并发起任务。
     */
    private void startTaskWithPrompt(final String type, final int units) {
        if (AppGlobal.isTaskBusy()) {
            Toast.makeText(this, R.string.detail_task_busy_other, Toast.LENGTH_LONG).show();
            return;
        }
        if (!AppGlobal.acquireTask()) {
            // 判过之后到真正抢占之间仍有并发窗口，抢不到同样拒绝
            Toast.makeText(this, R.string.detail_task_busy_other, Toast.LENGTH_LONG).show();
            return;
        }
        taskGateOwned = true;
        CryptoKeyPrompt.show(this, key -> {
            if (isFinishing() || isDestroyed()) {
                releaseGateIfOwned();
                Arrays.fill(key, (char) 0);
                return;
            }
            beginTaskUi(type);
            final List<KeyListItem> keyItems = buildKeyItemsSnapshot();
            AppExecutors.get().networkIO().execute(() -> {
                try {
                    if (TYPE_FORGE.equals(type)) {
                        BatchForgeTask.batchForgeAllResume(getApplicationContext(),
                                ForgeManageActivity.this, keyItems, units, key);
                    } else {
                        BatchClaimVestingTask.batchClaimAllResume(getApplicationContext(),
                                ForgeManageActivity.this, keyItems, key);
                    }
                } finally {
                    Arrays.fill(key, (char) 0);
                    // 任务同步返回即结束：统一收尾（幂等，领取任务自己的 onTaskFinished 也会走到）
                    runOnUiThread(ForgeManageActivity.this::finishTask);
                }
            });
        }, this::releaseGateIfOwned);
    }

    /** 任务启动前清掉上次残留的停止/取消标记，否则任务一开头就自行退出 */
    private void beginTaskUi(String type) {
        running = true;
        runningType = type;
        stopRequested = false;
        Web3AndroidUtil.resetStop();
        Web3AndroidUtil.resetCancel();
        tvProgress.setText("");
        applyButtonState();
    }

    /**
     * 任务收尾（幂等）：清停止态、放闸门、恢复按钮，然后重拉链上数据——
     * 共建/领取刚改过链上状态，行值与汇总卡必须刷新。
     */
    private void finishTask() {
        if (!running && !taskGateOwned) return;
        running = false;
        runningType = null;
        stopRequested = false;
        Web3AndroidUtil.resetStop();
        Web3AndroidUtil.resetCancel();
        releaseGateIfOwned();
        tvProgress.setText("");
        applyButtonState();
        startQuery();
    }

    /** 「就停在这里」：逐号串行的任务没有押金/锁仓风险，走立即取消（当前账号处理完就停） */
    private void requestStop() {
        if (!running || stopRequested) return;
        stopRequested = true;
        Web3AndroidUtil.requestCancel();
        appendUiLog(null, "⏸ 已请求停止：当前账号处理完就停，已上链的交易不回滚");
        applyButtonState();
    }

    /** 释放自己抢到的跨页闸门；任务收尾与验密弹窗取消共用 */
    private void releaseGateIfOwned() {
        if (taskGateOwned) {
            taskGateOwned = false;
            AppGlobal.releaseTask();
        }
    }

    /**
     * 底部按钮运行态：空闲两个都可点；运行中只有当前任务的活动按钮可点（红底「停止」），
     * 另一个置灰。已请求停止后活动按钮也置灰（文案「停止中」）。
     */
    private void applyButtonState() {
        boolean idle = !running;
        setFooterButton(btnForge, tvBtnForge, idle, TYPE_FORGE.equals(runningType),
                R.string.forge_manage_btn_forge, COLOR_FORGE_BLUE);
        setFooterButton(btnClaim, tvBtnClaim, idle, TYPE_CLAIM_VESTING.equals(runningType),
                R.string.forge_manage_btn_claim, COLOR_CLAIM_GREEN);
    }

    private void setFooterButton(View btn, TextView label, boolean idle, boolean active,
                                 int labelRes, int tintColor) {
        boolean clickable = idle || (active && !stopRequested);
        btn.setClickable(clickable);
        btn.setAlpha(clickable ? 1f : 0.4f);
        if (active) {
            label.setText(stopRequested
                    ? R.string.common_btn_stopping : R.string.common_btn_stop_after_round);
            btn.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.btn_stop)));
        } else {
            label.setText(labelRes);
            btn.setBackgroundTintList(ColorStateList.valueOf(tintColor));
        }
    }

    /** 任务输入快照：只带有效地址的启用账号（与任务内部过滤同口径） */
    private List<KeyListItem> buildKeyItemsSnapshot() {
        List<KeyListItem> list = new ArrayList<>();
        for (RowState row : rows) {
            KeyListItem it = row.item;
            if (it.enabled && it.address != null && !it.address.isEmpty()) list.add(it);
        }
        return list;
    }

    // endregion

    // region 弹窗

    /**
     * 批量共建份数弹窗（复刻主界面 {@code MainDialogHelper.showForgeDialog}）：
     * 输入框 + 实时合计预览，确认把份数写回 {@code FuntangConfig.forgeUnits} 并落盘。
     * 越界时确认键不 dismiss，错误文案写进预览行。
     */
    private void showForgeUnitsDialog() {
        final int keyCount = buildKeyItemsSnapshot().size();
        int padDp = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padDp, padDp, padDp, 0);
        TextView tvLabel = new TextView(this);
        tvLabel.setText(R.string.forge_dialog_units_label);
        final EditText etUnits = new EditText(this);
        etUnits.setInputType(InputType.TYPE_CLASS_NUMBER);
        etUnits.setText(String.valueOf(FuntangConfig.forgeUnits));
        etUnits.setSelection(etUnits.getText().length());
        etUnits.setHint(getString(R.string.forge_dialog_units_hint_fmt, 1, FuntangConfig.MAX_FORGE_UNITS));
        final TextView tvPreview = new TextView(this);
        tvPreview.setPadding(0, padDp / 2, 0, 0);
        root.addView(tvLabel);
        root.addView(etUnits);
        root.addView(tvPreview);

        etUnits.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                updateForgePreview(tvPreview, s.toString(), keyCount);
            }
        });
        updateForgePreview(tvPreview, String.valueOf(FuntangConfig.forgeUnits), keyCount);

        AlertDialog dialog = new AlertDialog.Builder(this, R.style.AppDialog)
                .setTitle(R.string.forge_dialog_title)
                .setView(root)
                .setPositiveButton(R.string.forge_btn_confirm, null)
                .setNegativeButton(R.string.btn_cancel, null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int units;
            try {
                units = Integer.parseInt(etUnits.getText().toString().trim());
            } catch (Exception e) {
                units = -1;
            }
            if (units < 1 || units > FuntangConfig.MAX_FORGE_UNITS) {
                updateForgePreview(tvPreview, etUnits.getText().toString(), keyCount);
                return;
            }
            FuntangConfig.forgeUnits = units;
            FuntangConfig.saveConfig(this);
            dialog.dismiss();
            startTaskWithPrompt(TYPE_FORGE, units);
        });
    }

    /** 份数实时预览：越界提示区间，合法则按「每号出资 · 号数 · 合计」给出金额概览 */
    private void updateForgePreview(TextView tv, String raw, int keyCount) {
        int units;
        try {
            units = Integer.parseInt(raw.trim());
        } catch (Exception e) {
            units = -1;
        }
        if (units < 1 || units > FuntangConfig.MAX_FORGE_UNITS) {
            tv.setText(getString(R.string.forge_err_units_range, 1, FuntangConfig.MAX_FORGE_UNITS));
            return;
        }
        BigInteger amount = FuntangConfig.forgeAmountFor(units);
        BigInteger total = amount.multiply(BigInteger.valueOf(Math.max(keyCount, 0)));
        tv.setText(getString(R.string.forge_dialog_amount_preview_fmt,
                TokenContractApi.fmtToken(amount), keyCount, TokenContractApi.fmtToken(total)));
    }

    /** 批量领取共建释放确认弹窗：口径说明 + 二次确认，确认后走验密与任务 */
    private void showClaimConfirmDialog() {
        final int keyCount = buildKeyItemsSnapshot().size();
        String desc = getString(R.string.claim_vesting_dialog_desc_fmt, keyCount);
        new AlertDialog.Builder(this, R.style.AppDialog)
                .setTitle(R.string.claim_vesting_dialog_title)
                .setMessage(desc)
                .setPositiveButton(R.string.claim_vesting_btn_confirm, (d, w) -> {
                    d.dismiss();
                    startTaskWithPrompt(TYPE_CLAIM_VESTING, 0);
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .create()
                .show();
    }

    // endregion

    // region 任务回调与日志

    /** 任务日志：先上屏，再在子线程落库（与主界面同口径） */
    @Override
    public void onLog(String keyNo, String type, String msg) {
        String safeKeyNo = (keyNo == null || keyNo.trim().isEmpty()) ? null : keyNo.trim();
        String safeType = (type == null || type.trim().isEmpty()) ? null : type.trim();
        final long timeMs = System.currentTimeMillis();
        appendLogToUi(safeKeyNo, msg, timeMs);
        AppExecutors.get().networkIO().execute(() ->
                AppLogDbHelper.getInstance(this).insertLog(safeKeyNo, safeType, msg, timeMs));
    }

    /** 领取任务结束回调（任务线程触发）：切回主线程统一收尾 */
    @Override
    public void onTaskFinished(String type) {
        runOnUiThread(this::finishTask);
    }

    /** 只上屏不落库的页面级日志（停止提示等非任务过程信息） */
    public void appendUiLog(String keyNo, String msg) {
        String safeKeyNo = (keyNo == null || keyNo.trim().isEmpty()) ? null : keyNo.trim();
        appendLogToUi(safeKeyNo, msg, System.currentTimeMillis());
    }

    private void appendLogToUi(final String safeKeyNo, final String msg, final long timeMs) {
        runOnUiThread(() -> {
            if (isFinishing()) return;
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
            StringBuilder sb = new StringBuilder();
            sb.append("[").append(sdf.format(new Date(timeMs))).append("]");
            if (safeKeyNo != null) sb.append("[").append(safeKeyNo).append("]");
            sb.append(msg);
            tvLog.append(sb.toString() + "\n");
            scrollLog.post(() -> scrollLog.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    // endregion

    // region 列表适配器

    /** 单行状态：本地账号 + 链上共建释放快照 */
    private static class RowState {
        final KeyListItem item;
        /** 链上快照；null = 无地址或未查到，行内展示占位 */
        VestingContractApi.VestingSnapshot snap;
        /** 是否已查过链上（查过才按 snap 渲染，否则显示「同步中」） */
        boolean queried;

        RowState(KeyListItem item) {
            this.item = item;
        }

        String keyNo() {
            return (item.customCode != null && !item.customCode.isEmpty())
                    ? item.customCode : item.displayNo;
        }
    }

    class ForgeAdapter extends RecyclerView.Adapter<RowVH> {

        @NonNull
        @Override
        public RowVH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_forge_manage, parent, false);
            return new RowVH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull RowVH h, int position) {
            bindRow(h, position);
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        private void bindRow(RowVH h, int index) {
            RowState row = rows.get(index);
            h.tvSeq.setText(String.valueOf(index + 1));
            h.tvKeyNo.setText(row.keyNo());
            h.tvAddr.setText(row.item.address == null || row.item.address.isEmpty()
                    ? getString(R.string.common_placeholder) : row.item.address);

            if (!row.queried) {
                // 窄单元格放「…」而不是长文案（列宽只有屏幕的 1/5）
                setCellPending(h);
                return;
            }
            if (row.snap == null) {
                setCellPlaceholder(h);
                return;
            }
            VestingContractApi.VestingSnapshot s = row.snap;
            // 份额 = 两期出资合计 × 5（1 fLGNS = 5 FT）
            BigInteger share = s.firstContribution.add(s.secondContribution)
                    .multiply(BigInteger.valueOf(5));
            h.tvFirst.setText(TokenContractApi.fmtToken(s.firstContribution));
            h.tvSecond.setText(TokenContractApi.fmtToken(s.secondContribution));
            h.tvShare.setText(TokenContractApi.fmtToken(share));
            h.tvClaimed.setText(TokenContractApi.fmtToken(s.claimed));
            h.tvClaimable.setText(TokenContractApi.fmtToken(s.claimable));
            // 可领 > 0 用橙色突出，一眼看出哪些号有得领
            h.tvClaimable.setTextColor(s.claimable.signum() > 0
                    ? 0xFFE65100 : getColor(R.color.text_secondary));
        }

        private void setCellPending(RowVH h) {
            int gray = 0xFF9E9E9E;
            h.tvFirst.setText("…"); h.tvFirst.setTextColor(gray);
            h.tvSecond.setText("…"); h.tvSecond.setTextColor(gray);
            h.tvShare.setText("…"); h.tvShare.setTextColor(gray);
            h.tvClaimed.setText("…"); h.tvClaimed.setTextColor(gray);
            h.tvClaimable.setText("…"); h.tvClaimable.setTextColor(gray);
        }

        private void setCellPlaceholder(RowVH h) {
            String ph = getString(R.string.common_placeholder);
            int gray = getColor(R.color.text_secondary);
            h.tvFirst.setText(ph); h.tvFirst.setTextColor(gray);
            h.tvSecond.setText(ph); h.tvSecond.setTextColor(gray);
            h.tvShare.setText(ph); h.tvShare.setTextColor(gray);
            h.tvClaimed.setText(ph); h.tvClaimed.setTextColor(gray);
            h.tvClaimable.setText(ph); h.tvClaimable.setTextColor(gray);
        }
    }

    /** 明细行 ViewHolder：序号/编号/地址 + 一期/二期/份额/已领/可领五个数值单元格 */
    static class RowVH extends RecyclerView.ViewHolder {
        final TextView tvSeq, tvKeyNo, tvAddr;
        final TextView tvFirst, tvSecond, tvShare, tvClaimed, tvClaimable;

        RowVH(View v) {
            super(v);
            tvSeq = v.findViewById(R.id.tv_seq);
            tvKeyNo = v.findViewById(R.id.tv_key_no);
            tvAddr = v.findViewById(R.id.tv_addr);
            tvFirst = v.findViewById(R.id.tv_first);
            tvSecond = v.findViewById(R.id.tv_second);
            tvShare = v.findViewById(R.id.tv_share);
            tvClaimed = v.findViewById(R.id.tv_claimed);
            tvClaimable = v.findViewById(R.id.tv_claimable);
        }
    }

    // endregion
}
