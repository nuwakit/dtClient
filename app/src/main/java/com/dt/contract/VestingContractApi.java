package com.dt.contract;

import android.util.Log;

import com.dt.model.FuntangConfig;
import com.dt.util.Web3AndroidUtil;

import org.web3j.crypto.ECKeyPair;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

import java.math.BigInteger;

/**
 * 共建释放（Vesting，凌烟阁决·共建计划）链上访问层：手写 ABI 编码/解码，
 * 交易流程复用 {@link TokenContractApi} 底座（签名 → 广播 → 等回执），
 * 不依赖 web3j 的合约封装（{@code FunctionReturnDecoder} 在 API 24 上会因
 * {@code BigInteger(byte[],int,int)} 缺失而 {@code NoSuchMethodError} 崩溃）。
 *
 * <p>函数选择器来源：官网前端 chunk-352724HZ.js 的 vesting/coBuild ABI 清单 +
 * 本地 keccak 计算，与 dtClient 已有选择器双锚点互证（{@code startTime()}=0x78e97925、
 * {@code flgns()}=0x73487842 与既有常量完全一致）。</p>
 *
 * <p>规则口径（官网凌烟阁规·共建卷）：1 fLGNS = 5 FT 份额；一期 180 天、二期 200 天，
 * 第 20 天起按秒释放（分段线性 bps 表）；{@code claim()} 无参，两期合并领取，
 * 可领 = 已释放 − 已领，有新增可再领。出资明细（一期/二期 fLGNS）在共建合约上，
 * 用 {@code firstContributionOf/secondContributionOf} 查询。</p>
 */
public final class VestingContractApi {

    private VestingContractApi() { }

    // region 函数选择器（keccak 前 4 字节，双锚点验证）

    /** {@code claim()}：Vesting 无参领取，两期释放合并打进该号钱包（FT） */
    private static final String SEL_CLAIM = "0x4e71d92d";
    /** {@code getClaimable(address)}：该号当前可领取的释放（wei，FT） */
    private static final String SEL_GET_CLAIMABLE = "0xa583024b";
    /** {@code getClaimed(address)}：该号累计已领取（wei，FT） */
    private static final String SEL_GET_CLAIMED = "0xeb46260e";
    /** {@code firstClaimed(address)}：一期累计已领取（wei，FT） */
    private static final String SEL_FIRST_CLAIMED = "0xe5b1d39c";
    /** {@code secondClaimed(address)}：二期累计已领取（wei，FT） */
    private static final String SEL_SECOND_CLAIMED = "0xe5c06593";
    /** {@code getTotalAmount(address)}：该号累计应释放总额（wei，FT，两期合计） */
    private static final String SEL_GET_TOTAL_AMOUNT = "0x0e13b9bd";
    /** {@code firstContributionOf(address)}：共建合约上该号一期出资（wei，fLGNS） */
    private static final String SEL_FIRST_CONTRIBUTION_OF = "0x8b7d246e";
    /** {@code secondContributionOf(address)}：共建合约上该号二期出资（wei，fLGNS） */
    private static final String SEL_SECOND_CONTRIBUTION_OF = "0x8465ed65";

    // endregion

    // region 数据模型

    /**
     * 单地址共建释放快照（一次只读批量拉齐，供共建管理页行展示复用）。
     *
     * <p>金额单位都是 wei（18 位小数）；构造即全部给 0，
     * 查询失败时保留默认值而不是抛异常，避免一个字段异常拖垮整行展示。</p>
     */
    public static class VestingSnapshot {
        /** 一期出资（fLGNS，wei） */
        public BigInteger firstContribution = BigInteger.ZERO;
        /** 二期出资（fLGNS，wei） */
        public BigInteger secondContribution = BigInteger.ZERO;
        /** 累计应释放总额（FT，wei） */
        public BigInteger totalAmount = BigInteger.ZERO;
        /** 累计已领取（FT，wei） */
        public BigInteger claimed = BigInteger.ZERO;
        /** 当前可领取（FT，wei） */
        public BigInteger claimable = BigInteger.ZERO;
    }

    // endregion

    // region 只读查询

    /** 通用 uint 读：拼 selector + 地址字，取第 0 个字；RPC 失败返回 null 由调用方降级 */
    private static BigInteger callUint(Web3j web3j, String to, String selector, String addrWord) {
        try {
            String hex = TokenContractApi.ethCallRaw(web3j, to, selector + addrWord);
            return TokenContractApi.decodeUint256At(hex, 0);
        } catch (Exception e) {
            Log.d("RPC_VESTING", "callUint[" + selector + "] 失败：" + e.getMessage());
            return null;
        }
    }

    /** {@code getClaimable(address)} 容错版：RPC 失败按 0（展示口径「查不到不算有」） */
    public static BigInteger callClaimable(Web3j web3j, String addr) {
        BigInteger v = callUint(web3j, FuntangConfig.VESTING_ADDR, SEL_GET_CLAIMABLE,
                TokenContractApi.addrWord(addr));
        return v == null ? BigInteger.ZERO : v;
    }

    /**
     * {@code getClaimable(address)} 严格版：查询失败直接抛异常。
     *
     * <p>与容错版分工同 {@code ArenaContractApi.callArenaClaimableStrict}：
     * 领取任务需要区分「真的没得领」与「没查到」，用本版让失败显式浮出。</p>
     */
    public static BigInteger callClaimableStrict(Web3j web3j, String addr) throws Exception {
        return TokenContractApi.decodeUint256At(
                TokenContractApi.ethCallRaw(web3j, FuntangConfig.VESTING_ADDR,
                        SEL_GET_CLAIMABLE + TokenContractApi.addrWord(addr)), 0);
    }

    /** {@code getClaimed(address)}：累计已领取（FT，wei）；RPC 失败按 0 */
    public static BigInteger callClaimed(Web3j web3j, String addr) {
        BigInteger v = callUint(web3j, FuntangConfig.VESTING_ADDR, SEL_GET_CLAIMED,
                TokenContractApi.addrWord(addr));
        return v == null ? BigInteger.ZERO : v;
    }

    /** {@code firstClaimed(address)}：一期累计已领取（FT，wei）；RPC 失败按 0 */
    public static BigInteger callFirstClaimed(Web3j web3j, String addr) {
        BigInteger v = callUint(web3j, FuntangConfig.VESTING_ADDR, SEL_FIRST_CLAIMED,
                TokenContractApi.addrWord(addr));
        return v == null ? BigInteger.ZERO : v;
    }

    /** {@code secondClaimed(address)}：二期累计已领取（FT，wei）；RPC 失败按 0 */
    public static BigInteger callSecondClaimed(Web3j web3j, String addr) {
        BigInteger v = callUint(web3j, FuntangConfig.VESTING_ADDR, SEL_SECOND_CLAIMED,
                TokenContractApi.addrWord(addr));
        return v == null ? BigInteger.ZERO : v;
    }

    /** {@code getTotalAmount(address)}：累计应释放总额（FT，wei）；RPC 失败按 0 */
    public static BigInteger callGetTotalAmount(Web3j web3j, String addr) {
        BigInteger v = callUint(web3j, FuntangConfig.VESTING_ADDR, SEL_GET_TOTAL_AMOUNT,
                TokenContractApi.addrWord(addr));
        return v == null ? BigInteger.ZERO : v;
    }

    /** {@code firstContributionOf(address)}：共建合约上该号一期出资（fLGNS，wei）；RPC 失败按 0 */
    public static BigInteger callFirstContributionOf(Web3j web3j, String addr) {
        BigInteger v = callUint(web3j, FuntangConfig.FORGE_ADDR, SEL_FIRST_CONTRIBUTION_OF,
                TokenContractApi.addrWord(addr));
        return v == null ? BigInteger.ZERO : v;
    }

    /** {@code secondContributionOf(address)}：共建合约上该号二期出资（fLGNS，wei）；RPC 失败按 0 */
    public static BigInteger callSecondContributionOf(Web3j web3j, String addr) {
        BigInteger v = callUint(web3j, FuntangConfig.FORGE_ADDR, SEL_SECOND_CONTRIBUTION_OF,
                TokenContractApi.addrWord(addr));
        return v == null ? BigInteger.ZERO : v;
    }

    /**
     * 单地址共建释放快照：一次拉齐出资/总额/已领/可领，供共建管理页行展示复用。
     *
     * <p>只做只读查询、不发交易；任一单项查询失败按 0 处理（行内展示占位），
     * 不抛出异常拖垮整批。</p>
     */
    public static VestingSnapshot fetchSnapshot(Web3j web3j, String addr) {
        VestingSnapshot s = new VestingSnapshot();
        s.firstContribution = callFirstContributionOf(web3j, addr);
        s.secondContribution = callSecondContributionOf(web3j, addr);
        s.totalAmount = callGetTotalAmount(web3j, addr);
        s.claimed = callClaimed(web3j, addr);
        s.claimable = callClaimable(web3j, addr);
        return s;
    }

    // endregion

    // region 交易写入

    /**
     * 领取共建释放（{@code claim()}，无参，打 Vesting 合约）：
     * 两期可领释放合并打进该号钱包（FT）。
     *
     * <p>链上口径与 claimArenaRewards 一致：claimable=0 时调用也不 revert（幂等空转），
     * 但会白烧 gas，所以批量任务先查 {@link #callClaimableStrict} 只对 &gt;0 的号发交易。</p>
     */
    public static TransactionReceipt doClaim(Web3j web3j, ECKeyPair ecKeyPair,
                                             BigInteger nonce, BigInteger gasPrice,
                                             TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_CLAIM_VESTING, FuntangConfig.VESTING_ADDR,
                SEL_CLAIM, hook);
    }

    /** 领取共建释放的便捷重载（不需要崩溃恢复落盘） */
    public static TransactionReceipt doClaim(Web3j web3j, ECKeyPair ecKeyPair,
                                             BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doClaim(web3j, ecKeyPair, nonce, gasPrice, null);
    }

    // endregion
}
