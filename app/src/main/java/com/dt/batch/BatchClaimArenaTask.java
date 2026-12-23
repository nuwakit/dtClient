package com.dt.batch;

import android.content.Context;
import android.util.Log;

import com.dt.R;
import com.dt.contract.ArenaContractApi;
import com.dt.contract.TokenContractApi;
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
 * 批量领取奖励：逐号把五类可领奖励领进各号自己的钱包（FT）——
 * 擂台（RewardLedger）/ 帅旗日赏（BannerLedger）/ 师承（LineageLedger）/ 御赐封赏（StipendLedger）/ 宗门大奖（SectLedger）。
 *
 * <p>每类都是「无参 claim，作用于 msg.sender」两步式：</p>
 * <ol>
 *   <li><b>claimable 预检</b>：只读查该类可领额，等于 0 直接跳过——链上实测无参 claim 对 0 不 revert
 *   （幂等空转），但会白烧 gas；各领取窗口由可领读数天然界定（窗口未开 {@code lineageClaimableOf} 等直接返回 0），
 *   故本任务不另做星期判定；</li>
 *   <li><b>claim 领取</b>：对应 {@code claimXxx()} 无参上链，可领金额全部进该号钱包。</li>
 * </ol>
 *
 * <p>断点语义：逐号串行、单笔失败只记该号失败（已上链的交易不回滚，revert 不重试），
 * 停止请求在当前账号处理完后生效。一个账号内 nonce 只读一次，成功或 revert（均已上链消耗 nonce）后自增；
 * 广播成功但等回执超时的失败路径会 resync 对齐链上实际 nonce，避免后续领用旧值连锁失败。
 * 五类全为 0 时既不读 nonce 也不发交易。中途异常后重来会以链上最新 claimable 重新预检，天然幂等。</p>
 */
public final class BatchClaimArenaTask {

    /** 失败环节标记（写 failure_log 与 onKeyFailure 的 failType） */
    private static final String FAIL_TYPE = "CLAIM";

    private BatchClaimArenaTask() { }

    /**
     * 任务主入口（在后台线程调用；回调可能来自本线程，UI 侧自己切主线程）。
     *
     * @param appCtx     应用上下文（取字符串资源用，不持有 Activity）
     * @param cb         日志/失败/结果回调，通常为主界面
     * @param keyList    启用的账号清单（真实私钥行，调试地址池不参与）
     * @param sessionKey 会话密码（解密私钥用，本方法不负责清零）
     */
    public static void batchClaimAllResume(Context appCtx, TaskLogCallback cb,
                                           List<KeyListItem> keyList,
                                           char[] sessionKey) {
        int success = 0, failed = 0;

        logcb(cb, "", appCtx.getString(R.string.claim_arena_log_start, keyList.size()));
        Web3j web3j = null;
        try {
            web3j = Web3AndroidUtil.dialAny();
            BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();
            // 相对 day = utcDay - genesisUtcDay，供御赐封赏窗口判定（读取失败按 0，封赏自然算不到即跳过）
            long relDay = 0L;
            try {
                BigInteger genesis = ArenaContractApi.callGenesisUtcDay(web3j);
                BigInteger ts = ArenaContractApi.callLatestBlockTimestamp(web3j);
                if (genesis.signum() > 0 && ts.signum() > 0) {
                    relDay = Math.max(0L, ts.longValue() / 86400L - genesis.longValue());
                }
            } catch (Exception e) {
                Log.d("BATCH_CLAIM_ARENA", "relDay 计算失败，封赏按 0 处理：" + Web3AndroidUtil.safeMessage(e));
            }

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
                    // 串号拦截：私钥推导地址与列表快照地址对不上就不发，防 nonce 与预检整体错位
                    String fromAddr = Web3AndroidUtil.getAddress(keyPair);
                    if (!k.address.equalsIgnoreCase(fromAddr)) {
                        failed++;
                        logcb(cb, keyNo, "❌ " + keyNo + " 失败：私钥地址与导入时不一致，已跳过");
                        if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, "私钥地址与导入时不一致");
                        continue;
                    }
                    boolean done = claimOne(appCtx, cb, web3j, keyPair, fromAddr, keyNo,
                            gasPrice, relDay);
                    if (done) success++; else failed++;
                } catch (Exception e) {
                    failed++;
                    String msg = Web3AndroidUtil.safeMessage(e);
                    logcb(cb, keyNo, "❌ " + keyNo + " 异常：" + msg);
                    if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, msg);
                }
            }
        } catch (Exception e) {
            Log.e("BATCH_CLAIM_ARENA", "节点连接失败", e);
            logcb(cb, "", "错误：领取任务节点异常：" + Web3AndroidUtil.safeMessage(e));
        } finally {
            if (web3j != null) {
                try { web3j.shutdown(); } catch (Exception ignore) { }
            }
        }
        logcb(cb, "", "批量领取结束：成功 " + success + " 个，失败/跳过 " + failed + " 个");
        if (cb != null) cb.onTaskFinished("CLAIM");
    }

    /**
     * 单账号五类领取：擂台 / 帅旗日赏 / 师承 / 御赐封赏 / 宗门大奖。
     *
     * <p>先只读拉齐五类可领额（全为 0 直接跳过，不读 nonce 不发交易），再逐类发无参 claim。
     * 一个账号内 nonce 只读一次，成功或 revert（均已上链消耗 nonce）后自增。</p>
     *
     * @param relDay 相对 day（utcDay - genesisUtcDay），供封赏窗口判定；由任务层按最新块时间算好传入
     * @return true 表示本号至少成功领取一类；false 表示无可领 / 全部跳过 / 失败
     */
    private static boolean claimOne(Context appCtx, TaskLogCallback cb, Web3j web3j,
                                    ECKeyPair keyPair, String addr, String keyNo,
                                    BigInteger gasPrice, long relDay) {
        // ① 五类可领额只读：擂台用严格版（区分「查询失败」与「无奖励」），其余容错版失败按 0 自然跳过
        BigInteger arena;
        try {
            arena = ArenaContractApi.callArenaClaimableStrict(web3j, addr);
        } catch (Exception e) {
            logcb(cb, keyNo, "❌ " + keyNo + " " + appCtx.getString(
                    R.string.claim_arena_log_query_fail, Web3AndroidUtil.safeMessage(e)));
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, "claimable 查询失败");
            return false;
        }
        BigInteger mining  = ArenaContractApi.callMiningRights(web3j, addr);
        BigInteger lineage = ArenaContractApi.callLineageClaimable(web3j, addr);
        BigInteger stipend = ArenaContractApi.callStipendClaimable(web3j, addr, relDay);
        BigInteger sect    = ArenaContractApi.callSectClaimable(web3j, addr);
        if (isZero(arena) && isZero(mining) && isZero(lineage) && isZero(stipend) && isZero(sect)) {
            logcb(cb, keyNo, keyNo + " " + appCtx.getString(R.string.claim_arena_log_skip_none));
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
        // nonceRef[0] 随每笔已上链交易（成功或 revert）自增，供本号后续类领取复用
        BigInteger[] nonceRef = { nonce };

        // ② 逐类领取（金额为 0 的类在 claimKind 内直接跳过）
        boolean ok = false;
        ok |= claimKind(cb, keyNo, web3j, keyPair, nonceRef, gasPrice, "竞技场奖励", arena,
                (w, kp, n, gp) -> ArenaContractApi.doClaimArenaRewards(w, kp, n, gp));
        ok |= claimKind(cb, keyNo, web3j, keyPair, nonceRef, gasPrice, "帅旗日赏", mining,
                (w, kp, n, gp) -> ArenaContractApi.doClaimMiningRights(w, kp, n, gp));
        ok |= claimKind(cb, keyNo, web3j, keyPair, nonceRef, gasPrice, "师承奖励", lineage,
                (w, kp, n, gp) -> ArenaContractApi.doClaimLineageRewards(w, kp, n, gp));
        ok |= claimKind(cb, keyNo, web3j, keyPair, nonceRef, gasPrice, "御赐封赏", stipend,
                (w, kp, n, gp) -> ArenaContractApi.doClaimStipend(w, kp, n, gp));
        ok |= claimKind(cb, keyNo, web3j, keyPair, nonceRef, gasPrice, "宗门大奖", sect,
                (w, kp, n, gp) -> ArenaContractApi.doClaimSectRewards(w, kp, n, gp));
        return ok;
    }

    /**
     * 单类领取：{@code claimable<=0} 直接跳过（不发交易不烧 gas）；否则用当前 nonce 发无参 claim，
     * 成功或 revert（均已上链消耗 nonce）后 nonceRef[0] 自增；普通异常（含广播成功但等回执超时）
     * 先经 {@code resyncNonce} 对齐链上实际 nonce 再返回，防本号后续领用旧 nonce 连锁失败。
     *
     * @return true 表示本类成功领取上链
     */
    private static boolean claimKind(TaskLogCallback cb, String keyNo, Web3j web3j, ECKeyPair keyPair,
                                     BigInteger[] nonceRef, BigInteger gasPrice, String label,
                                     BigInteger claimable, ClaimTx tx) {
        if (isZero(claimable)) return false;
        BigInteger nonce = nonceRef[0];
        try {
            logcb(cb, keyNo, keyNo + " 领取" + label + " " + TokenContractApi.fmtToken(claimable) + " FT");
            org.web3j.protocol.core.methods.response.TransactionReceipt rcpt =
                    tx.send(web3j, keyPair, nonce, gasPrice);
            // 日志用预检金额（查询与上链间有竞态，实领额以链上为准，不断言等值）
            logcb(cb, keyNo, keyNo + " ✅ " + label + " 已上链 "
                    + TokenContractApi.fmtToken(claimable) + " FT，tx=" + rcpt.getTransactionHash());
            nonceRef[0] = nonce.add(BigInteger.ONE);
            return true;
        } catch (TokenContractApi.RevertedTxException re) {
            nonceRef[0] = nonce.add(BigInteger.ONE); // revert 也已上链消耗 nonce
            logcb(cb, keyNo, "❌ " + keyNo + " " + label + " 已上链但失败(revert)，tx=" + re.txHash);
            if (cb != null) cb.onKeyFailure(keyNo, FAIL_TYPE, label + " reverted: " + re.getMessage());
            return false;
        } catch (Exception e) {
            logcb(cb, keyNo, "❌ " + keyNo + " " + label + " 领取失败：" + Web3AndroidUtil.safeMessage(e));
            // 可能是广播已成（nonce 已被链上消耗）但等回执超时：resync 对齐到链上实际 nonce，
            // 避免本号后续领取仍用旧值被节点以 nonce too low 拒绝而连锁失败
            nonceRef[0] = Web3AndroidUtil.resyncNonce(web3j,
                    Web3AndroidUtil.getAddress(keyPair), nonce);
            return false;
        }
    }

    /** null 或 ≤ 0 视为无可领 */
    private static boolean isZero(BigInteger v) {
        return v == null || v.compareTo(BigInteger.ZERO) <= 0;
    }

    /** 无参 claim 发送器：五类 doClaimXxx 的无 hook 重载签名一致，用 lambda 统一调度 */
    private interface ClaimTx {
        org.web3j.protocol.core.methods.response.TransactionReceipt send(
                Web3j web3j, ECKeyPair keyPair, BigInteger nonce, BigInteger gasPrice) throws Exception;
    }

    /** 统一日志出口：任务线程直调，MainActivity 侧自己保证线程安全 */
    private static void logcb(TaskLogCallback cb, String keyNo, String msg) {
        if (cb != null) cb.onLog(keyNo, "CLAIM", msg);
    }
}
