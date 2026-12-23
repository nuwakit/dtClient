package com.dt.batch;

import android.content.Context;
import android.util.Log;

import com.dt.R;
import com.dt.contract.TokenContractApi;
import com.dt.contract.VestingContractApi;
import com.dt.manager.AppGlobal;
import com.dt.manager.KeyStoreManager;
import com.dt.model.KeyListItem;
import com.dt.task.TaskLogCallback;
import com.dt.util.Web3AndroidUtil;

import org.web3j.crypto.ECKeyPair;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;

import java.math.BigInteger;
import java.util.List;
import java.util.Locale;

/**
 * 批量领取共建释放：逐号把 Vesting 合约里的共建释放领进各号自己的钱包（FT）。
 *
 * <p>两步式流程（与领取竞技场奖励同构，领取没有 approve 那套授权前置）：</p>
 * <ol>
 *   <li><b>claimable 预检</b>：只读查 {@code getClaimable(addr)}，等于 0 直接跳过该号——
 *   链上实测 claim 对 0 释放不 revert（幂等空转），但会白烧 gas；</li>
 *   <li><b>claim 领取</b>：{@code claim()} 无参上链（打 Vesting），
 *   两期已释放未领部分全部进该号钱包（FT）。</li>
 * </ol>
 *
 * <p>断点语义：逐号串行、单笔失败只记该号失败（已上链的交易不回滚，revert 不重试），
 * 停止请求在当前账号处理完后生效。中途异常后重来会以链上最新 claimable 重新预检，
 * 天然幂等（领过的释放 claimable 归 0 自动跳过）。</p>
 */
public final class BatchClaimVestingTask {

    /** 失败环节标记（写 failure_log 与 onKeyFailure 的 failType） */
    private static final String FAIL_TYPE = "CLAIM_VESTING";

    private BatchClaimVestingTask() { }

    /**
     * 任务主入口（在后台线程调用；回调可能来自本线程，UI 侧自己切主线程）。
     *
     * @param appCtx     应用上下文（取字符串资源用，不持有 Activity）
     * @param cb         日志/失败/结果回调，通常为共建管理页
     * @param keyList    启用的账号清单（真实私钥行，调试地址池不参与）
     * @param sessionKey 会话密码（解密私钥用，本方法不负责清零）
     */
    public static void batchClaimAllResume(Context appCtx, TaskLogCallback cb,
                                           List<KeyListItem> keyList,
                                           char[] sessionKey) {
        int success = 0, failed = 0;

        logcb(cb, "", appCtx.getString(R.string.claim_vesting_log_start, keyList.size()));
        Web3j web3j = null;
        try {
            web3j = Web3AndroidUtil.dialAny();
            BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();

            for (KeyListItem k : keyList) {
                if (Web3AndroidUtil.isStopRequested()) {
                    logcb(cb, "", "⏸ 已停止，剩余账号未领取（已上链的交易不回滚）");
                    break;
                }
                if (!k.enabled || k.address == null || k.address.isEmpty()) continue;
                String keyNo = (k.customCode != null && !k.customCode.isEmpty())
                        ? k.customCode : String.format(Locale.getDefault(), "%03d", k.keyId);
                try {
                    // 会话实例解密：验密在弹窗阶段已通过，这里拿不到会话就是真的过期了
                    KeyStoreManager mgr = AppGlobal.getKeyStoreManager();
                    String pk = mgr.decryptCipherText(k.cipherText, sessionKey);
                    ECKeyPair keyPair = Web3AndroidUtil.pkToKeyPair(pk);
                    boolean done = claimOne(appCtx, cb, web3j, keyPair, k.address, keyNo,
                            gasPrice);
                    if (done) success++; else failed++;
                } catch (Exception e) {
                    failed++;
                    String msg = Web3AndroidUtil.safeMessage(e);
                    logcb(cb, keyNo, "❌ " + keyNo + " 异常：" + msg);
                    if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, msg);
                }
            }
        } catch (Exception e) {
            Log.e("BATCH_CLAIM_VESTING", "节点连接失败", e);
            logcb(cb, "", "错误：领取共建释放任务节点异常：" + Web3AndroidUtil.safeMessage(e));
        } finally {
            if (web3j != null) {
                try { web3j.shutdown(); } catch (Exception ignore) { }
            }
        }
        logcb(cb, "", "批量领取共建释放结束：成功 " + success + " 个，失败/跳过 " + failed + " 个");
        if (cb != null) cb.onTaskFinished(FAIL_TYPE);
    }

    /**
     * 单账号两步式：claimable 预检 → claim。
     *
     * @return true 表示本次 claim 成功上链；false 表示跳过或失败（原因已写日志）
     */
    private static boolean claimOne(Context appCtx, TaskLogCallback cb, Web3j web3j,
                                    ECKeyPair keyPair, String addr, String keyNo,
                                    BigInteger gasPrice) {
        // ① claimable 预检：查询失败按失败留档（与「无释放跳过」区分），0 释放不发交易（claim 0 不 revert 但白烧 gas）
        BigInteger claimable;
        try {
            claimable = VestingContractApi.callClaimableStrict(web3j, addr);
        } catch (Exception e) {
            logcb(cb, keyNo, "❌ " + keyNo + " " + appCtx.getString(
                    R.string.claim_vesting_log_query_fail, Web3AndroidUtil.safeMessage(e)));
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, "claimable 查询失败");
            return false;
        }
        if (claimable.compareTo(BigInteger.ZERO) <= 0) {
            logcb(cb, keyNo, keyNo + " " + appCtx.getString(R.string.claim_vesting_log_skip_none));
            return false;
        }

        BigInteger nonce;
        try {
            nonce = web3j.ethGetTransactionCount(addr,
                    DefaultBlockParameterName.PENDING).send().getTransactionCount();
        } catch (Exception e) {
            logcb(cb, keyNo, "❌ " + keyNo + " 读取 nonce 失败：" + Web3AndroidUtil.safeMessage(e));
            return false;
        }

        // ② claim 领取
        try {
            logcb(cb, keyNo, keyNo + " " + appCtx.getString(
                    R.string.claim_vesting_log_claiming, TokenContractApi.fmtToken(claimable)));
            org.web3j.protocol.core.methods.response.TransactionReceipt rcpt =
                    VestingContractApi.doClaim(web3j, keyPair, nonce, gasPrice, null);
            // 日志用预检时金额（claimable 查询与上链之间有竞态，实领额以链上为准，不断言等值）
            logcb(cb, keyNo, appCtx.getString(R.string.claim_vesting_log_success,
                    TokenContractApi.fmtToken(claimable), rcpt.getTransactionHash()));
            return true;
        } catch (TokenContractApi.RevertedTxException re) {
            logcb(cb, keyNo, "❌ " + keyNo + " claim 已上链但失败(revert)，tx=" + re.txHash);
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, "claim reverted: " + re.getMessage());
            return false;
        } catch (Exception e) {
            logcb(cb, keyNo, "❌ " + keyNo + " claim 失败：" + Web3AndroidUtil.safeMessage(e));
            return false;
        }
    }

    /** 统一日志出口：任务线程直调，共建管理页侧自己保证线程安全 */
    private static void logcb(TaskLogCallback cb, String keyNo, String msg) {
        if (cb != null) cb.onLog(keyNo, FAIL_TYPE, msg);
    }
}
