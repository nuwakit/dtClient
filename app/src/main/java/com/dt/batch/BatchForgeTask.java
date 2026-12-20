package com.dt.batch;

import android.content.Context;
import android.util.Log;

import com.dt.R;
import com.dt.contract.ForgeContractApi;
import com.dt.contract.TokenContractApi;
import com.dt.manager.AppGlobal;
import com.dt.manager.KeyStoreManager;
import com.dt.model.FuntangConfig;
import com.dt.model.KeyListItem;
import com.dt.task.TaskLogCallback;
import com.dt.util.Web3AndroidUtil;

import org.web3j.crypto.ECKeyPair;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 批量共建出资：每个启用账号用自己的 fLGNS 向共建合约出资（出资人即账号本身）。
 *
 * <p>三段式流程（顺序不可调换，{@link ForgeContractApi} 类注释有合约侧依据）：</p>
 * <ol>
 *   <li><b>quote 预检</b>：只读判定该号这笔能不能打。合约侧规则（步进/下限/单笔上限/
 *   本期剩余/余额/授权）全部由 quote 给出原因码，客户端不再复刻一套判断，避免口径漂移；
 *   预检不通过直接跳过该号，不发任何上链交易（不烧 gas）。</li>
 *   <li><b>approve 补授权</b>：forgeStatus 带回的 {@code myAllowance} 不够本次金额时才补
 *   {@code approve(fLGNS → FORGE)}，且必须等这笔回执确认后再发 forge——
 *   forge 内部 {@code transferFrom}，授权没落账必 revert。</li>
 *   <li><b>forge 出资</b>：{@code forge(uint256)} 上链，成功记 txHash。</li>
 * </ol>
 *
 * <p>断点语义：逐号串行、单笔失败只记该号失败（已上链的交易不回滚，revert 不重试），
 * 停止请求在当前账号处理完后生效。同一账号内 approve/forge 用 pending nonce 连续递增，
 * 中途异常后重来会以链上最新 allowance/余额重新预检，天然幂等。</p>
 *
 * <p>份数口径：金额 = {@link FuntangConfig#forgeAmountFor(int)}（份 × 100 fLGNS），
 * 由主界面份数弹窗确认后快照传入，任务期间不再回读配置。</p>
 */
public final class BatchForgeTask {

    /** 失败环节标记（写 failure_log 与 onKeyFailure 的 failType） */
    private static final String FAIL_TYPE = "FORGE";

    private BatchForgeTask() { }

    /**
     * 任务主入口（在后台线程调用；回调可能来自本线程，UI 侧自己切主线程）。
     *
     * @param appCtx     应用上下文（取字符串资源用，不持有 Activity）
     * @param cb         日志/失败/结果回调，通常为主界面
     * @param keyList    启用的账号清单（真实私钥行，调试地址池不参与）
     * @param units      每号出资份数（1 份 = 100 fLGNS）
     * @param sessionKey 会话密码（解密私钥用，本方法不负责清零）
     */
    public static void batchForgeAllResume(Context appCtx, TaskLogCallback cb,
                                           List<KeyListItem> keyList, int units,
                                           char[] sessionKey) {
        final BigInteger amount = FuntangConfig.forgeAmountFor(units);
        final String amountStr = TokenContractApi.fmtToken(amount);
        int success = 0, failed = 0;
        Map<String, ForgeContractApi.ForgeStatus> statuses = new HashMap<>();

        logcb(cb, "", appCtx.getString(R.string.forge_log_start, amountStr, keyList.size()));
        Web3j web3j = null;
        try {
            web3j = Web3AndroidUtil.dialAny();
            BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();

            for (KeyListItem k : keyList) {
                if (Web3AndroidUtil.isStopRequested()) {
                    logcb(cb, "", "⏸ 已停止，剩余账号未出资（已上链的交易不回滚）");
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
                    boolean done = forgeOne(appCtx, cb, web3j, keyPair, k.address, keyNo,
                            amount, amountStr, gasPrice, statuses);
                    if (done) success++; else failed++;
                } catch (Exception e) {
                    failed++;
                    String msg = Web3AndroidUtil.safeMessage(e);
                    logcb(cb, keyNo, "❌ " + keyNo + " 异常：" + msg);
                    if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, msg);
                }
            }
        } catch (Exception e) {
            Log.e("BATCH_FORGE", "节点连接失败", e);
            logcb(cb, "", "错误：共建任务节点异常：" + Web3AndroidUtil.safeMessage(e));
        } finally {
            if (web3j != null) {
                try { web3j.shutdown(); } catch (Exception ignore) { }
            }
        }
        logcb(cb, "", "批量共建结束：成功 " + success + " 个，失败/跳过 " + failed + " 个");
        if (cb != null && !statuses.isEmpty()) cb.onBatchResult(statuses);
    }

    /**
     * 单账号三段式：quote 预检 → （按需）approve → forge。
     *
     * @return true 表示本次 forge 成功上链；false 表示跳过或失败（原因已写日志）
     */
    private static boolean forgeOne(Context appCtx, TaskLogCallback cb, Web3j web3j,
                                    ECKeyPair keyPair, String addr, String keyNo,
                                    BigInteger amount, String amountStr,
                                    BigInteger gasPrice,
                                    Map<String, ForgeContractApi.ForgeStatus> statuses) {
        // ① quote 预检：合约说“不行”就一分钱不上链；RPC 本身失败也保守跳过（宁可少打不可错打）
        ForgeContractApi.QuoteResult q = ForgeContractApi.callQuote(web3j, addr, amount);
        if (!q.ok) {
            String reason = q.reason == null
                    ? appCtx.getString(R.string.forge_toast_quoting) + "RPC失败"
                    : quoteReasonText(appCtx, q.reason);
            logcb(cb, keyNo, keyNo + " " + appCtx.getString(R.string.forge_log_skip_quote, reason));
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, reason);
            return false;
        }

        // ② forgeStatus：拿本号当前授权/贡献，顺带收集给主界面刷新
        ForgeContractApi.ForgeStatus s = null;
        try {
            s = ForgeContractApi.callForgeStatus(web3j, addr);
            statuses.put(addr, s);
        } catch (Exception ignore) {
            // 查不到授权就按“不足”处理，多一笔 approve 只花 gas 不出错，比盲发 forge 稳
        }

        BigInteger nonce = null;
        try {
            nonce = web3j.ethGetTransactionCount(addr,
                    DefaultBlockParameterName.PENDING).send().getTransactionCount();
        } catch (Exception e) {
            logcb(cb, keyNo, "❌ " + keyNo + " 读取 nonce 失败：" + Web3AndroidUtil.safeMessage(e));
            return false;
        }

        if (s == null || s.myAllowance.compareTo(amount) < 0) {
            try {
                logcb(cb, keyNo, keyNo + " " + appCtx.getString(R.string.forge_log_approve));
                ForgeContractApi.doApproveForge(web3j, keyPair, amount, nonce, gasPrice, null);
                nonce = nonce.add(BigInteger.ONE);
            } catch (TokenContractApi.RevertedTxException re) {
                logcb(cb, keyNo, "❌ " + keyNo + " approve 已上链但失败(revert)，tx=" + re.txHash);
                return false;
            } catch (Exception e) {
                logcb(cb, keyNo, "❌ " + keyNo + " approve 失败：" + Web3AndroidUtil.safeMessage(e));
                return false;
            }
        } else {
            logcb(cb, keyNo, keyNo + " " + appCtx.getString(R.string.forge_log_already_max_allowance));
        }

        // ③ forge：必须等 approve 回执之后才发（同一 nonce 序列，并发发会被节点乱序丢弃）
        try {
            logcb(cb, keyNo, keyNo + " " + appCtx.getString(R.string.forge_log_forging, amountStr));
            org.web3j.protocol.core.methods.response.TransactionReceipt rcpt =
                    ForgeContractApi.doForge(web3j, keyPair, amount, nonce, gasPrice, null);
            logcb(cb, keyNo, appCtx.getString(R.string.forge_log_success, amountStr, rcpt.getTransactionHash()));
            return true;
        } catch (TokenContractApi.RevertedTxException re) {
            logcb(cb, keyNo, "❌ " + keyNo + " forge 已上链但失败(revert)，tx=" + re.txHash);
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, "forge reverted: " + re.getMessage());
            return false;
        } catch (Exception e) {
            logcb(cb, keyNo, "❌ " + keyNo + " forge 失败：" + Web3AndroidUtil.safeMessage(e));
            return false;
        }
    }

    /** 合约错误码 → 界面文案（与 funding.js 前端提示同口径） */
    private static String quoteReasonText(Context appCtx, String reason) {
        if (reason == null || reason.isEmpty()) return appCtx.getString(R.string.forge_err_unknown);
        switch (reason) {
            case "NOT_OPEN":          return appCtx.getString(R.string.forge_err_not_open);
            case "PAUSED":            return appCtx.getString(R.string.forge_err_paused);
            case "FINALIZED":         return appCtx.getString(R.string.forge_err_finalized);
            case "ZERO":              return appCtx.getString(R.string.forge_err_zero);
            case "STEP":              return appCtx.getString(R.string.forge_err_step);
            case "BELOW_MIN":         return appCtx.getString(R.string.forge_err_below_min);
            case "ABOVE_FIRST_MAX":   return appCtx.getString(R.string.forge_err_above_first_max);
            case "ABOVE_REMAINING":   return appCtx.getString(R.string.forge_err_above_remaining);
            case "BALANCE":           return appCtx.getString(R.string.forge_err_balance);
            case "ALLOWANCE":         return appCtx.getString(R.string.forge_err_allowance);
            default:                  return appCtx.getString(R.string.forge_err_unknown) + "：" + reason;
        }
    }

    /** 统一日志出口：任务线程直调，MainActivity 侧自己保证线程安全 */
    private static void logcb(TaskLogCallback cb, String keyNo, String msg) {
        if (cb != null) cb.onLog(keyNo, "FORGE", msg);
    }
}
