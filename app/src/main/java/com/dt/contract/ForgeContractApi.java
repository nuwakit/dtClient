package com.dt.contract;

import android.util.Log;

import com.dt.model.FuntangConfig;
import com.dt.util.Web3AndroidUtil;

import org.web3j.crypto.ECKeyPair;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

import java.math.BigInteger;

/**
 * 共建合约（FuntangCoBuild，0xffd9…1111）访问层：forgeStatus / quote / forge。
 *
 * <p>全部走手写 hex 编解码（同 {@link TokenContractApi} 的约定，规避 web3j
 * {@code FunctionReturnDecoder} 的 API 24 兼容问题）。四个选择器均取自官网前端
 * funding.js 的 ABI，并经链上 eth_call 实测（forgeStatus 解出一期已满、
 * contributorCount=889，与官网页面一致；quote 正常返回错误码；flgns 回读代币地址）。</p>
 *
 * <p>出资流程（三段式）：{@code quote} 预检（只读，判定该号该笔能不能打、卡在哪条规则）
 * → {@code approve(fLGNS → FORGE)}（不足才补授权）→ {@code forge(amount)}。
 * 顺序不能反：forge 内部 {@code transferFrom}，没有授权必 revert。</p>
 */
public class ForgeContractApi {

    /** {@code forgeStatus(address)} 选择器（keccak 现算 0x71f68d11，链上实测返回 17 字裸 tuple） */
    private static final String SEL_FORGE_STATUS = "0x71f68d11";
    /** {@code quote(address,uint256)} 选择器 */
    private static final String SEL_QUOTE = "0x8f79306e";
    /** {@code forge(uint256)} 选择器 */
    private static final String SEL_FORGE = "0xa94e834b";

    /** 共建合约地址（值统一收敛到 FuntangConfig） */
    public static final String FORGE_ADDR = FuntangConfig.FORGE_ADDR;

    // region 数据模型

    /**
     * {@code forgeStatus(address)} 的返回解构（tuple 共 17 个字，下标即 ABI 顺序）。
     *
     * <p>金额单位都是 wei（18 位小数）；构造即全部给 0/false，
     * 解码时某个字越界就保留默认值而不是抛异常，避免一个字段异常拖垮整行展示。</p>
     */
    public static class ForgeStatus {
        /** [0] 共建是否开启（一期满额后为 false） */
        public boolean open;
        /** [1] 是否暂停 */
        public boolean paused;
        /** [2] 是否已结算 finalize */
        public boolean finalized;
        /** [3] 当前轮次（uint8：1=一期，2=二期） */
        public int round;
        /** [4] 一期额度（300 万 fLGNS） */
        public BigInteger firstRoundFLGNS = BigInteger.ZERO;
        /** [5] 二期额度（1000 万 fLGNS） */
        public BigInteger secondRoundFLGNS = BigInteger.ZERO;
        /** [6] 累计已募（wei） */
        public BigInteger totalFLGNS = BigInteger.ZERO;
        /** [7] 当期剩余额度（wei）：0 表示当前轮已满 */
        public BigInteger remaining = BigInteger.ZERO;
        /** [8] 合约持有代币余额（wei） */
        public BigInteger held = BigInteger.ZERO;
        /** [9] 贡献者数量 */
        public BigInteger contributorCount = BigInteger.ZERO;
        /** [10] 本地址一期已贡献（wei） */
        public BigInteger myFirst = BigInteger.ZERO;
        /** [11] 本地址二期已贡献（wei） */
        public BigInteger mySecond = BigInteger.ZERO;
        /** [12] 本地址对合约的当前授权额度（wei） */
        public BigInteger myAllowance = BigInteger.ZERO;
        /** [13] 本地址 fLGNS 钱包余额（wei） */
        public BigInteger myBalance = BigInteger.ZERO;
        /** [14] 本地址下一笔最小可投（wei） */
        public BigInteger minNext = BigInteger.ZERO;
        /** [15] 本地址下一笔最大可投（wei） */
        public BigInteger maxNext = BigInteger.ZERO;
        /** [16] 单笔步进（wei，恒为 100 fLGNS） */
        public BigInteger step = BigInteger.ZERO;

        /** 本地址累计贡献（一期+二期） */
        public BigInteger myTotal() {
            return myFirst.add(mySecond);
        }
    }

    /**
     * {@code quote(address,uint256)} 的返回解构：(bool ok, string reason)。
     *
     * <p>reason 为合约侧错误码（NOT_OPEN/PAUSED/FINALIZED/ZERO/STEP/BELOW_MIN/
     * ABOVE_FIRST_MAX/ABOVE_REMAINING/BALANCE/ALLOWANCE），ok=true 时为空串。</p>
     */
    public static class QuoteResult {
        /** 该笔是否可投 */
        public boolean ok;
        /** 不可投的合约侧原因码；查询本身失败时为 null（区别于「合约说不行」） */
        public String reason;

        public QuoteResult(boolean ok, String reason) {
            this.ok = ok;
            this.reason = reason;
        }
    }

    // endregion

    // region 只读查询

    /**
     * 查询某地址的共建状态（主界面卡片与批量任务的主要数据源）。
     *
     * <p>返回体是 17 个字的裸 tuple（字段全是值类型、无动态 offset 头），
     * 下标即 ABI 顺序，链上实测长度 17*64 hex。旧注释声称的“顶层先包一层 offset”
     * 不存在，依赖 open=false 时 offset 恰好为 0 才能解对——open=true 会直接错位，
     * 已改为按裸 tuple 解码。</p>
     *
     * @throws Exception RPC 返回错误或长度不足
     */
    public static ForgeStatus callForgeStatus(Web3j web3j, String addr) throws Exception {
        String data = SEL_FORGE_STATUS + TokenContractApi.addrWord(addr);
        String hex = TokenContractApi.ethCallRaw(web3j, FORGE_ADDR, data);
        String clean = Numeric.cleanHexPrefix(hex == null ? "" : hex);
        if (clean.length() < 17 * 64) throw new Exception("forgeStatus 返回体过短");
        ForgeStatus s = new ForgeStatus();
        s.open = wordNonZero(clean, 0, 0);
        s.paused = wordNonZero(clean, 0, 1);
        s.finalized = wordNonZero(clean, 0, 2);
        s.round = TokenContractApi.decodeUint256At(hex, 3).intValue();
        s.firstRoundFLGNS = TokenContractApi.decodeUint256At(hex, 4);
        s.secondRoundFLGNS = TokenContractApi.decodeUint256At(hex, 5);
        s.totalFLGNS = TokenContractApi.decodeUint256At(hex, 6);
        s.remaining = TokenContractApi.decodeUint256At(hex, 7);
        s.held = TokenContractApi.decodeUint256At(hex, 8);
        s.contributorCount = TokenContractApi.decodeUint256At(hex, 9);
        s.myFirst = TokenContractApi.decodeUint256At(hex, 10);
        s.mySecond = TokenContractApi.decodeUint256At(hex, 11);
        s.myAllowance = TokenContractApi.decodeUint256At(hex, 12);
        s.myBalance = TokenContractApi.decodeUint256At(hex, 13);
        s.minNext = TokenContractApi.decodeUint256At(hex, 14);
        s.maxNext = TokenContractApi.decodeUint256At(hex, 15);
        s.step = TokenContractApi.decodeUint256At(hex, 16);
        return s;
    }

    /** 预检某地址某笔出资（只读，不上链）。查询失败返回 (false, null)，别当「合约拒绝」 */
    public static QuoteResult callQuote(Web3j web3j, String addr, BigInteger amount) {
        try {
            String data = SEL_QUOTE + TokenContractApi.addrWord(addr)
                    + TokenContractApi.wordHex(amount);
            String hex = TokenContractApi.ethCallRaw(web3j, FORGE_ADDR, data);
            String clean = Numeric.cleanHexPrefix(hex == null ? "" : hex);
            // 链上实测返回 4 字裸 tuple（无 offset 头）：bool | strOffset | len | data
            if (clean.length() < 3 * 64) return new QuoteResult(false, null);
            boolean ok = wordNonZero(clean, 0, 0);
            if (ok) return new QuoteResult(true, "");
            int strWordIdx = TokenContractApi.decodeUint256At(hex, 1).intValue() / 32;
            int len = TokenContractApi.decodeUint256At(hex, strWordIdx).intValue();
            if (len <= 0 || strWordIdx * 64 + 64 + len * 2 > clean.length()) {
                return new QuoteResult(false, "");
            }
            String raw = clean.substring(strWordIdx * 64 + 64, strWordIdx * 64 + 64 + len * 2);
            String reason = new String(Numeric.hexStringToByteArray(raw), java.nio.charset.StandardCharsets.UTF_8);
            return new QuoteResult(false, reason);
        } catch (Exception e) {
            Log.d("RPC_DEBUG", "quote[" + addr + "] 查询失败：" + Web3AndroidUtil.safeMessage(e));
            return new QuoteResult(false, null);
        }
    }

    /** 第 idx 个 32 字节字是否非零（bool 解码共用） */
    private static boolean wordNonZero(String cleanHex, int baseChars, int idx) {
        int start = baseChars + idx * 64;
        if (start + 64 > cleanHex.length()) return false;
        String word = cleanHex.substring(start, start + 64);
        return !word.matches("0+");
    }

    // endregion

    // region 交易写入

    /**
     * 共建出资（{@code forge(uint256 amount)}）：合约内部对 fLGNS 做 transferFrom，
     * 发交易前必须保证 {@code allowance ≥ amount}（{@link #doApproveForge}）。
     *
     * <p>gas 上限取 {@link FuntangConfig#GAS_LIMIT_FORGE}；revert 由
     * {@link TokenContractApi.RevertedTxException} 区分，业务层不重试 revert。</p>
     */
    public static TransactionReceipt doForge(Web3j web3j, ECKeyPair ecKeyPair, BigInteger amount,
                                             BigInteger nonce, BigInteger gasPrice,
                                             TokenContractApi.PreBroadcastHook hook) throws Exception {
        String data = SEL_FORGE + TokenContractApi.wordHex(amount);
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_FORGE, FORGE_ADDR, data, hook);
    }

    /** 出资用 forge 的便捷重载（不需要崩溃恢复） */
    public static TransactionReceipt doForge(Web3j web3j, ECKeyPair ecKeyPair, BigInteger amount,
                                             BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doForge(web3j, ecKeyPair, amount, nonce, gasPrice, null);
    }

    /**
     * 授权共建合约花掉自己的 fLGNS（forge 的 {@code transferFrom} 前提）。
     *
     * <p>token 走 {@link TokenContractApi#readTokenAddress}（flgns() 回读 + 缓存），
     * gas 固定 10 万；与 forge 之间有 nonce 依赖，调用方必须先等本笔回执。</p>
     */
    public static TransactionReceipt doApproveForge(Web3j web3j, ECKeyPair ecKeyPair, BigInteger amount,
                                                    BigInteger nonce, BigInteger gasPrice,
                                                    TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.doApprove(web3j, ecKeyPair, TokenContractApi.readTokenAddress(web3j),
                FORGE_ADDR, amount, nonce, gasPrice, hook);
    }

    // endregion
}
