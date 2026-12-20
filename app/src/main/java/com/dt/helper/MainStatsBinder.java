package com.dt.helper;

import android.app.Activity;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.List;

import com.dt.R;
import com.dt.ui.adapter.AccountStatsAdapter;

/**
 * 主界面统计面板绑定器。
 *
 * <p>只负责「汇总栏这几个 View 的取值与渲染」：同步进度条开关、失败态提示、
 * 就绪值/占位切换，以及按行重算汇总（入场费、排队人数、FT 总余额、赏功合计）。
 * 它不碰 statsSeq/statsPhase、accountStatsAdapter、链上 RPC 编排——那些仍由 MainActivity
 * 持有，本类只做「拿到值之后怎么画」。</p>
 *
 * <p>线程模型沿用调用方约定：所有 View 写入方法都必须在主线程调用（MainActivity 的
 * 网络回调已通过 {@code runOnUiThread} 收敛到主线程）。{@link #formatToken} 无状态、可任意线程调用。</p>
 */
public class MainStatsBinder {

    private final Activity activity;
    private final TextView tvSummaryEnterLabel;
    private final TextView tvSummaryEnter;
    private final TextView tvSummaryTodayWin;
    private final TextView tvSummaryTotalWin;
    private final TextView tvSummaryPrize;
    // 汇总行下方的同步细进度条：批量查询期间显示，查完隐藏
    private final ProgressBar pbStatsSync;

    public MainStatsBinder(Activity activity,
                           TextView tvSummaryEnterLabel, TextView tvSummaryEnter,
                           TextView tvSummaryTodayWin, TextView tvSummaryTotalWin,
                           TextView tvSummaryPrize, ProgressBar pbStatsSync) {
        this.activity = activity;
        this.tvSummaryEnterLabel = tvSummaryEnterLabel;
        this.tvSummaryEnter = tvSummaryEnter;
        this.tvSummaryTodayWin = tvSummaryTodayWin;
        this.tvSummaryTotalWin = tvSummaryTotalWin;
        this.tvSummaryPrize = tvSummaryPrize;
        this.pbStatsSync = pbStatsSync;
    }

    /** 汇总栏在失败态下兼作重试入口：把点击监听挂到出资数视图上（其余状态点按无副作用）。 */
    public void setEnterClickListener(View.OnClickListener listener) {
        if (tvSummaryEnter != null) {
            tvSummaryEnter.setOnClickListener(listener);
        }
    }

    // 同步细进度条开关：整列表的同步信号只在这里表达，不在行上重复；
    // 显示时把进度归零，避免上一次刷新的比例残留
    public void showSyncBar(boolean show) {
        if (pbStatsSync != null) {
            if (show) pbStatsSync.setProgress(0);
            pbStatsSync.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * 同步进度条按比例推进：进度按「逐地址预检快照」一波查询计。
     * 用确定进度而不是一直转的不确定条，地址多时用户能看到数字在涨。
     */
    public void updateSyncProgress(int doneUnits, int totalUnits) {
        if (pbStatsSync == null || totalUnits <= 0) return;
        pbStatsSync.setProgress((int) Math.min(100L, doneUnits * 100L / totalUnits));
    }

    // 统计不可用：汇总栏改成提示语兼重试入口，避免用户把占位 0 当真实数据
    public void showStatsUnavailable() {
        showSyncBar(false);
        tvSummaryEnter.setText(R.string.stats_load_failed_retry);
        tvSummaryTodayWin.setText(R.string.common_placeholder);
        tvSummaryTotalWin.setText(R.string.common_placeholder);
        tvSummaryPrize.setText(R.string.common_placeholder);
    }

    /** 地址数标签：直接写出地址数，配合数值位理解「每个号当前竞技场状态」 */
    public void setEnterLabel(int addrCount) {
        tvSummaryEnterLabel.setText(activity.getString(R.string.summary_enter_label_fmt, addrCount));
    }

    /** 首轮链上统计未回来：数值位一律占位（进度由下方细进度条表达），别把占位 0 当真实合计。 */
    public void showPlaceholders() {
        tvSummaryEnter.setText(R.string.common_placeholder);
        tvSummaryTodayWin.setText(R.string.common_placeholder);
        tvSummaryTotalWin.setText(R.string.common_placeholder);
        tvSummaryPrize.setText(R.string.common_placeholder);
    }

    /**
     * 就绪态数值：入场费(FT) · 排队人数 · FT 总余额 · 赏功合计（擂台/帅旗/师承/封赏/宗门五类之和）。
     * 入场费/排队人数是全局位（所有地址同值），取任一就绪行；一个都没查到（null）时占位，不伪造 0。
     */
    public void showReadyValues(BigInteger entryFee, BigInteger waitingCount,
                                BigInteger sumBalance, BigInteger sumRewards) {
        tvSummaryEnter.setText(entryFee == null
                ? activity.getString(R.string.common_placeholder) : formatToken(entryFee));
        tvSummaryTodayWin.setText(waitingCount == null
                ? activity.getString(R.string.common_placeholder)
                : activity.getString(R.string.common_count_fmt, waitingCount.longValue()));
        tvSummaryTotalWin.setText(formatToken(sumBalance));
        tvSummaryPrize.setText(formatToken(sumRewards));
    }

    /**
     * 按当前已回填的行重算汇总栏（同步进度由顶部细进度条表达，这里只出数字）。
     *
     * <p>口径：pending/unknown 行整体排除；入场费/排队人数取任一就绪行的全局位
     * （所有地址同值）；FT 总余额与赏功合计是就绪行加总（赏功合计 = 每行五类可领之和）。</p>
     */
    public void refreshSummary(List<AccountStatsAdapter.AccountStatsItem> rows, int total) {
        BigInteger sumBalance = BigInteger.ZERO;
        BigInteger sumRewards = BigInteger.ZERO;
        BigInteger entryFee = null;
        BigInteger waitingCount = null;
        for (AccountStatsAdapter.AccountStatsItem it : rows) {
            if (it.pending || it.unknown) continue;
            if (it.ftBalance != null) sumBalance = sumBalance.add(it.ftBalance);
            sumRewards = sumRewards.add(it.totalClaimable());
            if (entryFee == null && it.entryFee != null) entryFee = it.entryFee;
            if (waitingCount == null && it.waitingCount != null) waitingCount = it.waitingCount;
        }
        tvSummaryEnterLabel.setText(activity.getString(R.string.summary_enter_label_fmt, total));
        showReadyValues(entryFee, waitingCount, sumBalance, sumRewards);
    }

    /** 金额展示：wei 转 18 位小数并保留 2 位（四舍五入）。 */
    public static String formatToken(BigInteger wei) {
        if (wei == null) return "0.00";
        BigDecimal bd = new BigDecimal(wei)
                .divide(new BigDecimal(BigInteger.TEN.pow(18)), 2, RoundingMode.HALF_UP);
        return bd.toPlainString();
    }
}
