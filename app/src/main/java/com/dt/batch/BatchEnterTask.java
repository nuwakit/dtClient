package com.dt.batch;

import android.content.Context;
import android.util.Log;

import com.dt.R;
import com.dt.contract.ArenaContractApi;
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
import java.util.List;
import java.util.Locale;

/**
 * 批量竞技场入场：每个启用账号用自己的 FT 报名当前对局（报名人即账号本身）。
 *
 * <p>三段式流程（顺序不可调换，{@link ArenaContractApi} 类注释有合约侧依据）：</p>
 * <ol>
 *   <li><b>previewJoin 预检</b>：只读判定该号这一场能不能打。判定链与官网前端 kn() 同口径
 *   （暂停/未开赛/已入队/已入座/体力 0/余额不足），并额外校 DAI 网络费（本链 Gas 是
 *   ERC20 DAI，按「approve + joinGame 两笔」的上限开销计，子号只被充了 FT 而未补 DAI 时
 *   交易会被节点静默拒掉）；预检不通过直接跳过该号，不发任何上链交易（不烧 gas）；</li>
 *   <li><b>approve 补授权</b>：FT 对 Arena 的授权不足「现金差额」（入场费 − 奖励抵扣）时补
 *   {@code approve(FT → Arena, 10000 FT)}（官网同款一次性额度），且必须等这笔回执确认后再入场——
 *   joinGame 内部 {@code transferFrom}，授权没落账必 revert；</li>
 *   <li><b>入场</b>：该号有可抵奖励时走 {@code joinGameWithRewards(credit)}（奖励先抵、现金补差额，
 *   {@code credit = min(claimable, entryFee)} 是合约合法入参区间），否则走 {@code joinGame()} 全额现金；
 *   成功即入等待队列（24 人满开赛）。</li>
 * </ol>
 *
 * <p>断点语义：逐号串行、单笔失败只记该号失败（已上链的交易不回滚，revert 不重试），
 * 停止请求在当前账号处理完后生效。同一账号内 approve/joinGame 用 pending nonce 连续递增，
 * 中途异常后重来会以链上最新队列/授权/余额重新预检，天然幂等。</p>
 *
 * <p>场次口径：每号入场 1 场（排队机制决定同一时刻只能排一次队，入队后要等 24 人满开赛），
 * 打满当日体力需要分批多次跑本任务。</p>
 */
public final class BatchEnterTask {

    /** 失败环节标记（写 failure_log 与 onKeyFailure 的 failType） */
    private static final String FAIL_TYPE = "ARENA";

    private BatchEnterTask() { }

    /**
     * 任务主入口（在后台线程调用；回调可能来自本线程，UI 侧自己切主线程）。
     *
     * @param appCtx     应用上下文（取字符串资源用，不持有 Activity）
     * @param cb         日志/失败/结果回调，通常为主界面
     * @param keyList    启用的账号清单（真实私钥行，调试地址池不参与）
     * @param sessionKey 会话密码（解密私钥用，本方法不负责清零）
     */
    public static void batchEnterAllResume(Context appCtx, TaskLogCallback cb,
                                           List<KeyListItem> keyList,
                                           char[] sessionKey) {
        int success = 0, failed = 0;

        logcb(cb, "", appCtx.getString(R.string.arena_log_start, keyList.size()));
        Web3j web3j = null;
        try {
            web3j = Web3AndroidUtil.dialAny();
            BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();

            // 任务级门禁只查一次：暂停/未开赛直接整批拦下，并把结果透传给每号预检（省掉每号的重复 RPC）
            boolean pausedTask = ArenaContractApi.callPaused(web3j);
            if (pausedTask) {
                logcb(cb, "", "❌ 任务中止：游戏已暂停");
                return;
            }
            BigInteger startTimeTask = ArenaContractApi.callVestingStartTime(web3j);
            if (startTimeTask.compareTo(BigInteger.ZERO) == 0) {
                logcb(cb, "", "❌ 任务中止：游戏未开放");
                return;
            }
            if (startTimeTask.compareTo(BigInteger.valueOf(System.currentTimeMillis() / 1000L)) > 0) {
                logcb(cb, "", "❌ 任务中止：未到开赛时间");
                return;
            }

            for (KeyListItem k : keyList) {
                if (Web3AndroidUtil.isStopRequested()) {
                    logcb(cb, "", "⏸ 已停止，剩余账号未入场（已上链的交易不回滚）");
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
                    boolean done = enterOne(appCtx, cb, web3j, keyPair, k.address, keyNo,
                            gasPrice, pausedTask, startTimeTask);
                    if (done) success++; else failed++;
                } catch (Exception e) {
                    failed++;
                    String msg = Web3AndroidUtil.safeMessage(e);
                    logcb(cb, keyNo, "❌ " + keyNo + " 异常：" + msg);
                    if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, msg);
                }
            }
        } catch (Exception e) {
            Log.e("BATCH_ENTER", "节点连接失败", e);
            logcb(cb, "", "错误：入场任务节点异常：" + Web3AndroidUtil.safeMessage(e));
        } finally {
            if (web3j != null) {
                try { web3j.shutdown(); } catch (Exception ignore) { }
            }
        }
        logcb(cb, "", "批量入场结束：成功 " + success + " 个，失败/跳过 " + failed + " 个");
        if (cb != null) cb.onTaskFinished("ARENA");
    }

    /**
     * 单账号三段式：previewJoin 预检 → （按需）approve → joinGame。
     *
     * @param pausedTask     任务级门禁查好的暂停状态（每号复用，不重复发 RPC）
     * @param startTimeTask  任务级门禁查好的开赛时间（每号复用，不重复发 RPC）
     * @return true 表示本次 joinGame 成功上链；false 表示跳过或失败（原因已写日志）
     */
    private static boolean enterOne(Context appCtx, TaskLogCallback cb, Web3j web3j,
                                    ECKeyPair keyPair, String addr, String keyNo,
                                    BigInteger gasPrice, boolean pausedTask,
                                    BigInteger startTimeTask) {
        // ① previewJoin 预检：只读判定「能不能打」（含 DAI 网络费口径），不通过不发任何上链交易
        ArenaContractApi.JoinPreview p;
        try {
            p = ArenaContractApi.fetchPreview(web3j, addr, pausedTask, startTimeTask, gasPrice);
        } catch (Exception e) {
            logcb(cb, keyNo, keyNo + " 预检查询失败：" + Web3AndroidUtil.safeMessage(e));
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, "预检查询失败");
            return false;
        }
        // 判定用刚拉好的快照（纯本地），不再重复发一套 RPC；
        // DAI 网络费不足也在 previewJoin 统一拦（口径见 ArenaContractApi#needGasOfJoin）
        String reason = ArenaContractApi.previewJoin(p);
        if (reason != null) {
            logcb(cb, keyNo, keyNo + " 跳过：" + reason);
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, reason);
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

        // ② approve 补授权：奖励先抵后只需现金差额，授权不足差额时一次性补 10000 FT（官网同款口径）
        BigInteger credit = ArenaContractApi.creditOf(p);
        BigInteger cashNeeded = p.entryFee.subtract(credit);
        if (p.ftAllowance.compareTo(cashNeeded) < 0) {
            try {
                logcb(cb, keyNo, keyNo + " 补授权 " + TokenContractApi.fmtToken(FuntangConfig.ARENA_APPROVE_AMOUNT)
                        + " FT → 竞技场");
                ArenaContractApi.doApproveArena(web3j, keyPair, nonce, gasPrice, null);
                nonce = nonce.add(BigInteger.ONE);
            } catch (TokenContractApi.RevertedTxException re) {
                logcb(cb, keyNo, "❌ " + keyNo + " approve 已上链但失败(revert)，tx=" + re.txHash);
                return false;
            } catch (Exception e) {
                logcb(cb, keyNo, "❌ " + keyNo + " approve 失败：" + Web3AndroidUtil.safeMessage(e));
                return false;
            }
        } else {
            logcb(cb, keyNo, keyNo + " 授权已足（" + TokenContractApi.fmtToken(p.ftAllowance) + " FT）");
        }

        // ③ 入场：有奖励先抵（joinGameWithRewards），无奖励全额现金（joinGame）；
        // 必须等 approve 回执之后才发（同一 nonce 序列，并发发会被节点乱序丢弃）
        try {
            org.web3j.protocol.core.methods.response.TransactionReceipt rcpt;
            if (credit.signum() > 0) {
                logcb(cb, keyNo, keyNo + " 入场（奖励抵扣 " + TokenContractApi.fmtToken(credit)
                        + " FT，现金补 " + TokenContractApi.fmtToken(cashNeeded)
                        + " FT，体力剩余 " + p.stamina + "）");
                rcpt = ArenaContractApi.doJoinGameWithRewards(web3j, keyPair, credit, nonce, gasPrice, null);
            } else {
                logcb(cb, keyNo, keyNo + " 入场（" + TokenContractApi.fmtToken(p.entryFee)
                        + " FT，体力剩余 " + p.stamina + "）");
                rcpt = ArenaContractApi.doJoinGame(web3j, keyPair, nonce, gasPrice, null);
            }
            logcb(cb, keyNo, appCtx.getString(R.string.arena_log_success, rcpt.getTransactionHash()));
            return true;
        } catch (TokenContractApi.RevertedTxException re) {
            logcb(cb, keyNo, "❌ " + keyNo + " joinGame 已上链但失败(revert)，tx=" + re.txHash);
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, "joinGame reverted: " + re.getMessage());
            return false;
        } catch (Exception e) {
            logcb(cb, keyNo, "❌ " + keyNo + " joinGame 失败：" + Web3AndroidUtil.safeMessage(e));
            return false;
        }
    }

    /** 统一日志出口：任务线程直调，MainActivity 侧自己保证线程安全 */
    private static void logcb(TaskLogCallback cb, String keyNo, String msg) {
        if (cb != null) cb.onLog(keyNo, "ARENA", msg);
    }
}
