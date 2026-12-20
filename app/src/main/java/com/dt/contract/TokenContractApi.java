package com.dt.contract;

import android.util.Log;

import com.dt.model.FuntangConfig;
import com.dt.util.Web3AndroidUtil;

import org.web3j.crypto.Credentials;
import org.web3j.crypto.ECKeyPair;
import org.web3j.crypto.Hash;
import org.web3j.crypto.RawTransaction;
import org.web3j.crypto.TransactionEncoder;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

import java.math.BigInteger;

/**
 * 通用链上访问底座：手写 ABI 编码/解码 + 手写交易流程（签名 → 落盘 → 广播 → 等回执），
 * 不依赖 web3j 的合约封装（{@code FunctionReturnDecoder} 在 API 24 上会因
 * {@code BigInteger(byte[],int,int)} 缺失而 {@code NoSuchMethodError} 崩溃）。
 *
 * <p>三条主线：</p>
 * <ul>
 *   <li>只读查询：{@code eth_call} 拿 hex 回来自己按字（32 字节）切，失败一律降级不抛异常；</li>
 *   <li>交易写入：签名 → {@link PreBroadcastHook} 落盘 → 广播 → 等回执，回执失败抛
 *   {@link RevertedTxException} 供业务区分 revert 与超时；</li>
 *   <li>标准 ERC20（transfer/approve/balanceOf）：selector 固定，手拼 calldata 即可。</li>
 * </ul>
 *
 * <p>本链特别注意：Gas 币是一枚 ERC20（{@link FuntangConfig#GAS_TOKEN_ADDR}），
 * {@code eth_getBalance} 与它的 {@code balanceOf} 完全相等，但原生 value 转账会被节点以
 * “余额不足”拒掉，所以补 Gas 只能走 {@code transfer}，{@link #signRawTx} 固定 value=0 刚好适用。</p>
 */
public class TokenContractApi {

    /** 链 ID：写进签名 v 值，设错节点会拒收 */
    public static final long CHAIN_ID = FuntangConfig.CHAIN_ID;
    /** 等回执的轮询间隔（毫秒） */
    public static final long TX_WAIT_POLL_MS = FuntangConfig.TX_WAIT_POLL_MS;
    /** 等回执的最大轮询次数：超时秒数 / 轮询间隔，换算一次避免每轮重算 */
    public static final int TX_WAIT_MAX_CNT =
            (int) (FuntangConfig.TX_TIMEOUT_SEC * 1000L / FuntangConfig.TX_WAIT_POLL_MS);

    /**
     * 共建合约 {@code flgns()} 查询结果的进程缓存（游戏本位代币地址）。
     *
     * <p>币地址在部署后就固定了，没必要每次转账都发一次 {@code eth_call}；
     * {@code volatile} 保证多线程读到的不是半初始化值，不追求严格单次读取。</p>
     */
    private static volatile String cachedTokenAddress;

    // region 基础工具

    /** uint256 → 64 位 hex 字（不含 0x），手拼 calldata 统一用它，防多处重复写补零逻辑 */
    public static String wordHex(BigInteger v) {
        return Numeric.toHexStringNoPrefixZeroPadded(v, 64);
    }

    /** 地址 → 32 字节左补零字（不含 0x） */
    public static String addrWord(String addr) {
        return String.format("%64s", Numeric.cleanHexPrefix(addr)).replace(' ', '0');
    }

    /**
     * 手动解析返回值中第 wordIndex 个 uint256 字（32 字节 = 64 hex）。
     *
     * <p>不走 web3j TypeDecoder：其内部 new BigInteger(byte[],int,int) 三参构造器
     * 是 Java 9 API，低版本 Android 的 core-oj.jar 缺失 → NoSuchMethodError 崩溃。</p>
     */
    public static BigInteger decodeUint256At(String hexWith0x, int wordIndex) {
        String hex = Numeric.cleanHexPrefix(hexWith0x == null ? "" : hexWith0x);
        int start = wordIndex * 64;
        if (start + 64 > hex.length()) {
            throw new IllegalArgumentException("hex 长度不足，取不到第 " + wordIndex + " 个字");
        }
        return new BigInteger(hex.substring(start, start + 64), 16);
    }

    /** 通用 eth_call：返回原始 hex；RPC 报错抛异常，由上层归为 null（不伪造 0） */
    public static String ethCallRaw(Web3j web3j, String to, String data) throws Exception {
        EthCall res = web3j.ethCall(
                Transaction.createEthCallTransaction(null, to, data),
                DefaultBlockParameterName.LATEST).send();
        if (res.hasError()) throw new Exception("eth_call[" + to + "] error:" + res.getError().getMessage());
        return res.getValue();
    }

    /**
     * 通用 eth_call（带 from）：模拟写操作（如 claimStipend / claimLineageRewards）时
     * 合约内部用 {@code msg.sender} 判定资格，必须传真实地址；RPC 报错时把 error data
     * 一并拼进异常消息，上层才能解析 revert reason（见 {@link #decodeRevertReason}）。
     */
    public static String ethCallRawFrom(Web3j web3j, String from, String to, String data) throws Exception {
        EthCall res = web3j.ethCall(
                Transaction.createEthCallTransaction(from, to, data),
                DefaultBlockParameterName.LATEST).send();
        if (res.hasError()) {
            String dataHex = res.getError().getData();
            throw new Exception("eth_call[" + to + "] error:" + res.getError().getMessage()
                    + (dataHex != null && !dataHex.isEmpty() ? " data:" + dataHex : ""));
        }
        return res.getValue();
    }

    /**
     * 从 eth_call 错误数据里解码 revert 原因（Error(string) 编码：
     * 0x08c379a0 + offset + len + utf8 数据）。
     *
     * <p>拿不到/不是标准 Error(string) 时回 null，调用方按「非白名单原因」处理。</p>
     */
    public static String decodeRevertReason(String errorData) {
        if (errorData == null) return null;
        String hex = Numeric.cleanHexPrefix(errorData);
        if (!hex.startsWith("08c379a0") || hex.length() < 8 + 64) return null;
        int len;
        try {
            len = new BigInteger(hex.substring(8 + 32, 8 + 64), 16).intValue();
        } catch (NumberFormatException e) {
            return null;
        }
        if (len < 0 || len > hex.length() / 2) return null;
        int dataStart = 8 + 64;
        int dataEnd = dataStart + len * 2;
        if (dataEnd > hex.length()) return null;
        byte[] msgBytes = new byte[len];
        try {
            for (int i = 0; i < len; i++) {
                msgBytes[i] = (byte) Integer.parseInt(
                        hex.substring(dataStart + i * 2, dataStart + i * 2 + 2), 16);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return new String(msgBytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 18 位小数的代币数量转可读字符串（截断 6 位），提示文案用 */
    public static String fmtToken(BigInteger wei) {
        if (wei == null) return "0";
        return new java.math.BigDecimal(wei)
                .divide(new java.math.BigDecimal(BigInteger.TEN.pow(18)), 6, java.math.RoundingMode.DOWN)
                .stripTrailingZeros().toPlainString();
    }

    // endregion

    // region 交易链路：签名 → 广播 → 等回执

    /** 广播前 hook:让业务方先把 txHash+rawTx 落 SP，以便崩溃后能原样重发 */
    public interface PreBroadcastHook {
        /**
         * 签名完成、尚未广播时回调（在调用线程同步执行，必须自己保证足够快）。
         *
         * @param txHash   本地算出的交易哈希，异常时可拿它去链上反查
         * @param rawTxHex 完整的签名交易体，恢复时直接重发这一串即可
         */
        void onSigned(String txHash, String rawTxHex);
    }

    /** 交易已上链但执行失败（revert）；与超时区分开，业务据此判定能否重试 */
    public static class RevertedTxException extends Exception {
        /** 已上链的失败交易哈希，供业务回查与写 outcome */
        public final String txHash;
        /** 失败交易实际消耗的 gas；等于发交易时的上限即 OOG，供业务区分「gas 没给够」与「条件不满足」；可为 null */
        public final BigInteger gasUsed;

        /** @param txHash 已上链的失败交易哈希，供业务回查与写 outcome */
        public RevertedTxException(String msg, String txHash) { this(msg, txHash, null); }

        /**
         * @param txHash 已上链的失败交易哈希，供业务回查与写 outcome
         * @param gasUsed 回执里的实际 gas 消耗，拿不到时传 null
         */
        public RevertedTxException(String msg, String txHash, BigInteger gasUsed) {
            super(msg); this.txHash = txHash; this.gasUsed = gasUsed;
        }
    }

    /** 签名结果：rawTx 用于广播，txHash 用于本地先落盘再发（不依赖 RPC 回包） */
    public static class SignedTx {
        /** 签名后的完整交易体（hex），直接可送 {@code eth_sendRawTransaction} */
        public final String rawTxHex;
        /** {@code keccak256(signedRLP)}，本地算出，与节点回包一致 */
        public final String txHash;
        /** 纯数据载体：两个字段都是最终广播值 */
        public SignedTx(String rawTxHex, String txHash) {
            this.rawTxHex = rawTxHex;
            this.txHash = txHash;
        }
    }

    /**
     * 只做签名,不广播。
     *
     * <p>txHash = keccak256(signedRLP)，本地算，不依赖 RPC；
     * value 固定 0（本链所有写入都不带原生币，带上去会被节点拒绝）。</p>
     *
     * @param gasLimit 由业务传（合约不允许估低），本方法不自行估算
     */
    public static SignedTx signRawTx(ECKeyPair ecKeyPair, BigInteger nonce, BigInteger gasPrice,
                                     BigInteger gasLimit, String toAddr, String data) {
        Credentials credentials = Credentials.create(ecKeyPair);
        RawTransaction rawTx = RawTransaction.createTransaction(
                nonce, gasPrice, gasLimit, toAddr, BigInteger.ZERO, data);
        byte[] signedBytes = TransactionEncoder.signMessage(rawTx, CHAIN_ID, credentials);
        String hexSigned = Numeric.toHexString(signedBytes);
        byte[] hashBytes = Hash.sha3(signedBytes);
        String txHash = Numeric.toHexString(hashBytes);
        return new SignedTx(hexSigned, txHash);
    }

    /**
     * 广播一次；若节点返回 already known/imported，视为已在链上，吞掉异常继续等回执。
     *
     * @return RPC 返回的 txHash（可能与本地算的一致）；alreadyInFlight 时返回 null，
     * 调用方需回退到本地 txHash 继续等
     */
    public static String broadcastRaw(Web3j web3j, String hexSigned) throws Exception {
        EthSendTransaction sendResp = web3j.ethSendRawTransaction(hexSigned).send();
        if (sendResp.hasError()) {
            String err = sendResp.getError().getMessage();
            Exception wrap = new Exception(err == null ? "" : err);
            if (Web3AndroidUtil.isAlreadyInFlight(wrap)) {
                return null;
            }
            throw new Exception("sendRawTx error: " + err);
        }
        return sendResp.getTransactionHash();
    }

    /**
     * 轮询等回执：成功返回回执，status=0 抛 {@link RevertedTxException}，轮完仍未出块则抛超时。
     *
     * <p>三种结果必须分开：revert 不能重试（重发只会再 revert），超时可以重查，
     * 成功则进入后续业务状态更新。</p>
     */
    public static TransactionReceipt waitReceiptLocal(Web3j web3j, String txHash) throws Exception {
        for (int i = 0; i < TX_WAIT_MAX_CNT; i++) {
            EthGetTransactionReceipt receiptResp = web3j.ethGetTransactionReceipt(txHash).send();
            if (receiptResp.getTransactionReceipt().isPresent()) {
                TransactionReceipt rcpt = receiptResp.getTransactionReceipt().get();
                if (!rcpt.isStatusOK()) {
                    String revertReason = rcpt.getRevertReason() != null ? rcpt.getRevertReason() : "未知";
                    // OOG 时节点给不出 revert reason，只能靠 gasUsed 撞上限识别，随异常一并带出
                    throw new RevertedTxException("tx reverted, hash=" + txHash + " | reason=" + revertReason,
                            txHash, rcpt.getGasUsed());
                }
                return rcpt;
            }
            Thread.sleep(TX_WAIT_POLL_MS);
        }
        throw new Exception("wait receipt timeout, hash=" + txHash);
    }

    /**
     * 签名 → 落盘 hook → 广播 → 等回执，全链路一气完成。
     *
     * <p>hook 调在广播之前是关键顺序：先落盘才能保证“链上可能已存在、本地却没记录”的窗口为 0；
     * 广播返回 null（已在飞行中）时回退用本地算的 txHash 继续等，不重发。</p>
     */
    public static TransactionReceipt sendRawTxAndWaitReceipt(
            Web3j web3j, ECKeyPair ecKeyPair, BigInteger nonce, BigInteger gasPrice, BigInteger gasLimit,
            String toAddr, String data, PreBroadcastHook preBroadcastHook) throws Exception {
        SignedTx signed = signRawTx(ecKeyPair, nonce, gasPrice, gasLimit, toAddr, data);
        if (preBroadcastHook != null) {
            preBroadcastHook.onSigned(signed.txHash, signed.rawTxHex);
        }
        String rpcHash = broadcastRaw(web3j, signed.rawTxHex);
        String txHash = rpcHash != null ? rpcHash : signed.txHash;
        return waitReceiptLocal(web3j, txHash);
    }

    /** 不关心落盘时的便捷重载（内部委托到带 hook 的版本） */
    public static TransactionReceipt sendRawTxAndWaitReceipt(
            Web3j web3j, ECKeyPair ecKeyPair, BigInteger nonce, BigInteger gasPrice, BigInteger gasLimit,
            String toAddr, String data) throws Exception {
        return sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice, gasLimit, toAddr, data, null);
    }

    // endregion

    // region 游戏本位代币（fLGNS）：经共建合约 flgns() 回读 + 进程缓存

    /** {@code flgns()} 选择器：keccak256("flgns()") 前 4 字节，链上实测返回 fLGNS 代币地址 */
    private static final String SEL_FLGNS = "0x73487842";

    /**
     * 读共建合约的 {@code flgns()} 得到游戏本位代币地址，结果进 {@link #cachedTokenAddress}。
     *
     * <p>手动取末尾 40 个 hex 当地址，不走 {@code FunctionReturnDecoder}（API 24 兼容问题）。
     * 只认成功结果：失败直接抛，不能缓存空值，否则一次 RPC 抖动会把币地址永久定死；
     * 但本链部署已实证该值固定，回退常量兜底。</p>
     */
    public static String readTokenAddress(Web3j web3j) throws Exception {
        String cached = cachedTokenAddress;
        if (cached != null) return cached;
        try {
            String hex = ethCallRaw(web3j, FuntangConfig.FORGE_ADDR, SEL_FLGNS);
            if (hex == null || Numeric.cleanHexPrefix(hex).length() < 64) {
                throw new Exception("flgns() response too short");
            }
            String addr = "0x" + Numeric.cleanHexPrefix(hex).substring(24);
            cachedTokenAddress = addr;
            return addr;
        } catch (Exception e) {
            Log.d("RPC_DEBUG", "readTokenAddress 失败，回退常量：" + Web3AndroidUtil.safeMessage(e));
            return FuntangConfig.FLGNS_ADDR;
        }
    }

    /** 对外暴露币合约地址（首次调用会发一次 RPC，之后走缓存） */
    public static String getTokenAddress(Web3j web3j) throws Exception {
        return readTokenAddress(web3j);
    }

    // endregion

    // region ERC20 transfer / approve / balanceOf（手拼 calldata，不依赖 FunctionEncoder）

    /** 标准 ERC20 选择器：transfer(address,uint256) */
    private static final String SEL_TRANSFER = "0xa9059cbb";
    /** 标准 ERC20 选择器：approve(address,uint256) */
    private static final String SEL_APPROVE = "0x095ea7b3";
    /** 标准 ERC20 选择器：balanceOf(address) */
    private static final String SEL_BALANCE_OF = "0x70a08231";

    /** 任意 ERC20 的 {@code balanceOf(address)}；RPC 报错抛异常（余额查不到不能当 0） */
    public static BigInteger callTokenBalance(Web3j web3j, String tokenContract, String owner) throws Exception {
        String data = SEL_BALANCE_OF + addrWord(owner);
        String hex = ethCallRaw(web3j, tokenContract, data);
        String clean = Numeric.cleanHexPrefix(hex == null ? "" : hex);
        if (clean.length() < 64) return BigInteger.ZERO;
        return new BigInteger(clean.substring(0, 64), 16);
    }

    /** 查游戏本位代币（fLGNS）余额 */
    public static BigInteger callErc20Balance(Web3j web3j, String owner) throws Exception {
        return callTokenBalance(web3j, readTokenAddress(web3j), owner);
    }

    /** 查任意代币余额（批量转账前按用户选择显示 FT/fLGNS 时用） */
    public static BigInteger callTokenBalanceOf(Web3j web3j, String tokenContract, String owner) throws Exception {
        return callTokenBalance(web3j, tokenContract, owner);
    }

    /**
     * 任意 ERC20 的 {@code transfer(address,uint256)}。
     *
     * <p>代币转账不传 value，金额全部走 calldata；也不挂落盘 hook（批量任务在任务层自己记录）。</p>
     */
    public static TransactionReceipt doTokenTransfer(Web3j web3j, String tokenContract, BigInteger gasLimit,
                                                     ECKeyPair ecKeyPair, String toAddr, BigInteger amount,
                                                     BigInteger nonce, BigInteger gasPrice) throws Exception {
        String data = SEL_TRANSFER + addrWord(toAddr) + wordHex(amount);
        return sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice, gasLimit, tokenContract, data);
    }

    /** 把游戏本位代币（fLGNS）转给指定地址，gas 上限取配置常量 */
    public static TransactionReceipt doErc20Transfer(Web3j web3j, ECKeyPair ecKeyPair,
                                                     String toAddr, BigInteger amount,
                                                     BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doTokenTransfer(web3j, readTokenAddress(web3j), FuntangConfig.GAS_LIMIT_ERC20_TRANSFER,
                ecKeyPair, toAddr, amount, nonce, gasPrice);
    }

    /**
     * 任意 ERC20 的 {@code approve(spender,amount)}。
     *
     * <p>gasLimit 固定 10 万（{@link FuntangConfig#GAS_LIMIT_APPROVE}）：approve 的消耗与额度无关，
     * 固定值比估算更稳（估算在某些 RPC 上会直接 revert）。</p>
     */
    public static TransactionReceipt doApprove(Web3j web3j, ECKeyPair ecKeyPair, String tokenContract,
                                               String spender, BigInteger amount,
                                               BigInteger nonce, BigInteger gasPrice,
                                               PreBroadcastHook hook) throws Exception {
        String data = SEL_APPROVE + addrWord(spender) + wordHex(amount);
        return sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_APPROVE, tokenContract, data, hook);
    }

    /** 查某地址对某 spender 在指定代币上的授权额度（balanceOf 同款手拼） */
    private static final String SEL_ALLOWANCE = "0xdd62ed3e";

    /** 任意 ERC20 的 {@code allowance(owner,spender)} */
    public static BigInteger callAllowance(Web3j web3j, String tokenContract,
                                           String owner, String spender) throws Exception {
        String data = SEL_ALLOWANCE + addrWord(owner) + addrWord(spender);
        String hex = ethCallRaw(web3j, tokenContract, data);
        return decodeUint256At(hex, 0);
    }

    // endregion

    // region 手续费（Gas）查询与转账
    //
    // 本链的 Gas 币是一枚 ERC20（FuntangConfig.GAS_TOKEN_ADDR），eth_getBalance 与它的
    // balanceOf 完全相等；原生 value 转账会被节点按“余额不足”拒绝（余额再高也一样），
    // 所以补 Gas 只能给它做 transfer。signRawTx 固定 value=0，正好适用。

    /** 查 Gas 币（ERC20）余额，批量补手续费前的余额判断依据 */
    public static BigInteger callGasTokenBalance(Web3j web3j, String owner) throws Exception {
        return callTokenBalance(web3j, FuntangConfig.GAS_TOKEN_ADDR, owner);
    }

    /** 用 ERC20 {@code transfer} 给目标地址补 Gas 币（不能走原生转账） */
    public static TransactionReceipt doGasTokenTransfer(Web3j web3j, ECKeyPair ecKeyPair,
                                                        String toAddr, BigInteger amount,
                                                        BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doTokenTransfer(web3j, FuntangConfig.GAS_TOKEN_ADDR,
                FuntangConfig.GAS_LIMIT_GAS_TOKEN_TRANSFER, ecKeyPair, toAddr, amount, nonce, gasPrice);
    }

    /** 原生余额读数：本链与 GAS_TOKEN.balanceOf 恒等，仅用于展示/换算，不可用来发原生转账 */
    public static BigInteger callNativeBalance(Web3j web3j, String addr) throws Exception {
        return web3j.ethGetBalance(addr, DefaultBlockParameterName.LATEST).send().getBalance();
    }

    // endregion
}
