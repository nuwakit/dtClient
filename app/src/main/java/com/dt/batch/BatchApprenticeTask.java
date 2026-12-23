package com.dt.batch;

import android.util.Log;

import com.dt.contract.ArenaContractApi;
import com.dt.contract.TokenContractApi;
import com.dt.manager.AppGlobal;
import com.dt.manager.KeyStoreManager;
import com.dt.model.FuntangConfig;
import com.dt.util.Web3AndroidUtil;

import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/**
 * 批量拜师任务：把「门徒管理」里启用账号逐个发 {@code bind(uint8 sect, address master)} 交易拜入主师傅门下。
 *
 * <p>与批量归集同构（多对一），但交易打到师徒登记簿（LineageRegistry）而不是代币合约，
 * 且由门徒自己的私钥签名——每个门徒都是一笔独立交易，nonce 各自现取。</p>
 *
 * <p><b>链上动作已接入（funtang 拜师函数已经本地 keccak + 字节码/链上实测）。</b>
 * {@link #execute} 逐号流程（私钥解析统一走 {@link BatchKeySupport}，缺钥/解密错/地址串号先拦截）：</p>
 * <ol>
 *   <li><b>取门派</b>：主师傅的 {@code sectOf(master)} 即拜入的门派 sect（为 0 表示师傅未入门，直接报错退出）；</li>
 *   <li><b>解密校验</b>：按 {@code Row.keyId} 从密钥库取密文解密，并校验解密地址与快照地址一致（防串号），
 *   后续链上查询与发送一律以私钥推导地址 {@code fromAddr} 为准；</li>
 *   <li><b>现查 masterOf</b>：已拜目标师傅→计入 skipped（幂等）；已拜他人→计入 failed
 *   （一次性绑定，改绑必 revert，不发交易）；未拜师才进入下一步；</li>
 *   <li><b>canBind 预检</b>：{@code canBind(apprentice,sect,master)} 为 false/revert 则计失败不发；</li>
 *   <li><b>DAI 网络费预检</b>：{@code callGasTokenBalance} 须覆盖单笔 gas 上限开销
 *   （{@code GAS_LIMIT_CLAIM_ARENA × gasPrice}，本链 Gas 是 ERC20 DAI），不足直接计失败不发；</li>
 *   <li><b>bind 上链</b>：{@code doLineageBind(web3j, keyPair, sect, master, nonce, gasPrice)}，nonce 按 fromAddr 现取。</li>
 * </ol>
 *
 * <p>单笔失败不重试、不影响后续账号（revert 不回滚）；取消请求在每笔前检查。</p>
 */
public final class BatchApprenticeTask {

    /** 一次性绑定链上动作尚未接入 funtang 合约函数时的统一护栏提示 */
    public static final String GUARDRAIL_MSG =
            "funtang 拜师合约函数(bind)待确认，当前仅保留入口";

    /** 一行门徒：私钥引用 + 展示信息 + 页面查询回来的拜师状态快照 */
    public static class Row {
        /** 展示编号（优先自定义编号） */
        public String code = "";
        /** 引用的私钥 id（key_entry._id） */
        public long keyId;
        /** 门徒地址（导入时快照） */
        public String address = "";
        /**
         * 页面阶段查到的当前师傅地址（""=未拜师，null=没查到）。
         * dtClient 侧 masterOf 读函数待确认，UI 先以 null 占位显示「状态待确认」。
         */
        public String masterOfAddr;
    }

    /** 拜师日志回调：文案已拼好，调用方只需追加到界面 */
    public interface LogCallback {
        /** @param message 单行日志，可能来自任意工作线程 */
        void onLog(String message);
    }

    /** 一次批量拜师的结果快照：成功/跳过/失败笔数 */
    public static class Result {
        /** 成功笔数（本批实际发出并成功的 bind） */
        public int success;
        /** 跳过笔数（已拜入目标师傅门下，属正常状态，不算失败） */
        public int skipped;
        /** 失败笔数（含私钥缺失、解密出错、地址串号、已拜他人、DAI 不足、查询失败、上链失败；单笔失败不影响后续账号） */
        public int failed;
    }

    private BatchApprenticeTask() { }

    /**
     * 执行批量拜师：逐号解密私钥 → 现查 masterOf → canBind 预检 → DAI 预检 → bind 上链。
     *
     * <p>在后台线程调用（{@code cb.onLog} 可能来自本线程，UI 侧自己切主线程）。
     * {@code keyPwd} 由调用方用后 {@code Arrays.fill} 清零。</p>
     *
     * @param toMasterAddr 主师傅地址（拜师目标）
     * @param rows         门徒行
     * @param keyPwd       私钥管理密码；调用方负责用后清零
     */
    public static Result execute(String toMasterAddr, List<Row> rows, char[] keyPwd,
                                 LogCallback cb) throws Exception {
        Result res = new Result();
        if (toMasterAddr == null || toMasterAddr.isEmpty()) {
            throw new Exception("未设置主师傅地址");
        }
        if (rows == null || rows.isEmpty()) return res;

        Web3j web3j = Web3AndroidUtil.dialAny();
        try {
            BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();
            // 门派 sect = 主师傅的 sectOf（拜师必须拜入师傅所在门派）；为 0 无法拜
            int sect = ArenaContractApi.callSectOf(web3j, toMasterAddr).intValue();
            if (sect <= 0) {
                throw new Exception("主师傅尚未入门派（sectOf=0），无法拜师");
            }

            // keyId → 私钥条目：Row 只引用私钥 id，执行时经 BatchKeySupport 解密并校验地址一致性
            KeyStoreManager mgr = AppGlobal.getKeyStoreManager();
            Map<Long, KeyStoreManager.KeyEntry> keyMap = BatchKeySupport.buildKeyMap(mgr);
            // 单笔 bind 的 gas 上限开销：DAI 预检以此为准（与 doLineageBind 的 gasLimit 口径一致）
            BigInteger oneGas = FuntangConfig.GAS_LIMIT_CLAIM_ARENA.multiply(gasPrice);

            for (Row r : rows) {
                if (Web3AndroidUtil.isStopRequested()) {
                    log(cb, "⏸ 已停止，剩余门徒未拜师（已上链的交易不回滚）");
                    break;
                }
                String who = r.code == null || r.code.isEmpty() ? r.address : r.code;
                if (r.address == null || r.address.isEmpty()) {
                    res.failed++;
                    log(cb, "❌ " + (who == null || who.isEmpty() ? "门徒行" : who)
                            + " 地址为空（导入数据不完整？），跳过");
                    continue;
                }
                try {
                    // ① 解密私钥并校验地址一致性（缺钥/解密错/串号在 resolve 内各计一次失败）；
                    //    后续预检查询与发送一律用私钥推导地址 fromAddr，不用快照地址
                    BatchKeySupport.Account acc = BatchKeySupport.resolve(keyMap, mgr,
                            r.keyId, keyPwd, who, r.address,
                            () -> res.failed++, msg -> log(cb, msg));
                    if (acc == null) continue;
                    // ② 现查 masterOf：已拜本师跳过，已拜他人计失败（改绑必 revert，不发）
                    String cur = ArenaContractApi.callMasterOf(web3j, acc.fromAddr);
                    if (!ArenaContractApi.ZERO_ADDR.equalsIgnoreCase(cur)) {
                        if (cur.equalsIgnoreCase(toMasterAddr)) {
                            res.skipped++;
                            log(cb, who + " 已拜入目标师傅，跳过");
                        } else {
                            res.failed++;
                            log(cb, "❌ " + who + " 已拜其他师傅（" + cur + "），一次性绑定不可改绑");
                        }
                        continue;
                    }
                    // ③ canBind 预检（只读）：false/revert 一律不发写交易
                    if (!ArenaContractApi.callCanBind(web3j, acc.fromAddr, sect, toMasterAddr)) {
                        res.failed++;
                        log(cb, "❌ " + who + " canBind 不通过（门派/资格不符或已拜），跳过");
                        continue;
                    }
                    // ④ DAI 网络费预检（本链 Gas 为 ERC20 DAI）：余额须够付单笔 gas 上限，否则必被拒
                    BigInteger gasBal = TokenContractApi.callGasTokenBalance(web3j, acc.fromAddr);
                    if (gasBal.compareTo(oneGas) < 0) {
                        res.failed++;
                        log(cb, "❌ " + who + " DAI 网络费不足（需 " + TokenContractApi.fmtToken(oneGas)
                                + "，现有 " + TokenContractApi.fmtToken(gasBal) + "），跳过");
                        continue;
                    }
                    // ⑤ nonce 按 fromAddr 现取 → bind 上链
                    BigInteger nonce = web3j.ethGetTransactionCount(acc.fromAddr,
                            DefaultBlockParameterName.PENDING).send().getTransactionCount();
                    log(cb, who + " 拜师 sect=" + sect + " master=" + shortAddr(toMasterAddr));
                    TransactionReceipt rcpt = ArenaContractApi.doLineageBind(
                            web3j, acc.keyPair, sect, toMasterAddr, nonce, gasPrice);
                    res.success++;
                    log(cb, "✅ " + who + " 拜师已上链，tx=" + rcpt.getTransactionHash());
                } catch (TokenContractApi.RevertedTxException re) {
                    res.failed++;
                    log(cb, "❌ " + who + " bind 已上链但失败(revert)，tx=" + re.txHash);
                } catch (Exception e) {
                    res.failed++;
                    log(cb, "❌ " + who + " 拜师异常：" + Web3AndroidUtil.safeMessage(e));
                }
            }
        } catch (Exception e) {
            Log.e("BATCH_APPRENTICE", "拜师任务异常", e);
            throw e;
        } finally {
            try { web3j.shutdown(); } catch (Exception ignore) { }
        }
        log(cb, "批量拜师结束：成功 " + res.success + "，跳过 " + res.skipped
                + "，失败 " + res.failed);
        return res;
    }

    /** 统一日志出口（cb 可能为 null） */
    private static void log(LogCallback cb, String msg) {
        if (cb != null) cb.onLog(msg);
    }

    /** 地址缩略（前 6 后 4），日志展示用 */
    private static String shortAddr(String addr) {
        if (addr == null || addr.isEmpty()) return "";
        return addr.length() > 10
                ? addr.substring(0, 6) + "..." + addr.substring(addr.length() - 4) : addr;
    }
}
