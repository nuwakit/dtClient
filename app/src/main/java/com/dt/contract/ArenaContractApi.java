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
 * 竞技场（凌烟阁决 Arena）链上访问层：全部方法都是手写 ABI 编码/解码，
 * 交易流程复用 {@link TokenContractApi} 底座（签名 → 广播 → 等回执），
 * 不依赖 web3j 的合约封装（{@code FunctionReturnDecoder} 在 API 24 上会因
 * {@code BigInteger(byte[],int,int)} 缺失而 {@code NoSuchMethodError} 崩溃）。
 *
 * <p>函数选择器来源：官网前端 player-wallet-ZHIPLSK5.js 的 ABI 清单 + 本地 keccak 计算，
 * 全部经链上 eth_call 实测验证（entryFee=90 FT、DAILY_STAMINA=12、SEATS_PER_GAME=24）。</p>
 *
 * <p>入场流程三段式（与官网前端 kn() 同口径）：</p>
 * <ol>
 *   <li><b>预检</b>：{@link #previewJoin} 只读判定（暂停/开赛/体力/入队/余额/DAI 网络费），不通过不发交易；</li>
 *   <li><b>approve 补授权</b>：FT 授权给 Arena 不足 90 FT 时，按官网口径一次性 approve
 *   {@link FuntangConfig#ARENA_APPROVE_AMOUNT}（10000 FT），必须等回执确认后再入场——
 *   joinGame 内部 {@code transferFrom}，授权没落账必 revert（"Arena: insufficient allowance"）；</li>
 *   <li><b>joinGame 入场</b>：{@code joinGame()} 无参上链，成功即入等待队列（24 人满开赛）。</li>
 * </ol>
 *
 * <p>本链特别注意：Gas 币是一枚 ERC20（{@link FuntangConfig#GAS_TOKEN_ADDR}），
 * 原生 value 转账会被节点以“余额不足”拒绝，所以补 Gas 只能走 {@code transfer}，
 * {@link TokenContractApi#signRawTx} 固定 value=0 刚好适用。</p>
 */
public final class ArenaContractApi {

    private ArenaContractApi() { }

    // region 函数选择器（keccak 前 4 字节，链上实测验证）

    /** {@code joinGame()}：入场并加入等待队列，入场费从 FT 授权额度扣（transferFrom） */
    private static final String SEL_JOIN_GAME = "0xd4f77b1c";
    /** {@code joinGameWithRewards(uint256)}：先用 arenaAmount 的竞技奖励抵入场费再入场 */
    private static final String SEL_JOIN_GAME_WITH_REWARDS = "0xadeb7b36";
    /** {@code getStamina(address)}：当前可用体力（每天 UTC 重置为 12） */
    private static final String SEL_GET_STAMINA = "0x3900e4ec";
    /** {@code players(address)}：返回 (timeMineStamina, lastStaminaDay) 快照 */
    private static final String SEL_PLAYERS = "0xe2eb41ff";
    /** {@code entryFee()}：入场费（当前 90 FT） */
    private static final String SEL_ENTRY_FEE = "0x072ea61c";
    /** {@code getWaitingCount()}：等待队列当前人数 */
    private static final String SEL_WAITING_COUNT = "0x3174d507";
    /** {@code waitingQueue(uint256)}：等待队列第 index 位地址 */
    private static final String SEL_WAITING_QUEUE = "0x4d97f8e1";
    /** {@code inQueue(address)}：是否还在等待队列中 */
    private static final String SEL_IN_QUEUE = "0x07c57902";
    /** {@code hasJoined(address)}：是否已参与当前场次 */
    private static final String SEL_HAS_JOINED = "0x877f4e12";
    /** {@code isEligible(address)}：入场资格（未绑定门派时为 false，仅提示不做硬门槛） */
    private static final String SEL_IS_ELIGIBLE = "0x66e305fd";
    /** {@code paused()}：合约是否暂停 */
    private static final String SEL_PAUSED = "0x5c975abb";
    /** {@code currentGameId()}：当前场次号 */
    private static final String SEL_CURRENT_GAME_ID = "0x536a3ddc";
    /** {@code startTime()}：Vesting 合约的开赛时间戳，0 表示未开赛 */
    private static final String SEL_VESTING_START_TIME = "0x78e97925";
    /** {@code arenaClaimableOf(address)}：RewardLedger 上该号可领取的竞技场奖励（wei） */
    private static final String SEL_ARENA_CLAIMABLE = "0x5b5079e3";
    /** {@code claimArenaRewards()}：RewardLedger 无参领取，奖励进该号钱包 */
    private static final String SEL_CLAIM_ARENA_REWARDS = "0x825d2b00";
    /** {@code claimMiningRights()}：BannerLedger 无参领取帅旗日赏（作用于 msg.sender） */
    private static final String SEL_CLAIM_MINING_RIGHTS = "0x4ad6fee9";
    /** {@code claimLineageRewards()}：LineageLedger 无参领取师承奖励（作用于 msg.sender） */
    private static final String SEL_CLAIM_LINEAGE_REWARDS = "0x96f10d01";
    /** {@code claimStipend()}：StipendLedger 无参领取御赐封赏（作用于 msg.sender） */
    private static final String SEL_CLAIM_STIPEND = "0xf4799515";
    /** {@code claimSectRewards()}：SectLedger 无参领取宗门大奖（作用于 msg.sender） */
    private static final String SEL_CLAIM_SECT_REWARDS = "0x24b3ca83";

    // endregion

    // region 师承登记（LineageRegistry：拜师）selector（官网前端 main-LD4BZQUY.js 人类可读 ABI + 本地 keccak + 字节码/链上实测）

    /** {@code masterOf(address)}：该号的师父地址（未拜师返回 0 地址） */
    private static final String SEL_MASTER_OF = "0x3fd98363";
    /** {@code sectOf(address)}：该号门派（uint8，0=未入门） */
    private static final String SEL_SECT_OF = "0xae04d923";
    /** {@code apprenticeCount(address)}：该师父已收徒弟数 */
    private static final String SEL_APPRENTICE_COUNT = "0x4ce7432a";
    /** {@code canBind(address,uint8,address)}：拜师预检，返回 bool（apprentice, sect, master） */
    private static final String SEL_CAN_BIND = "0xee38d6f3";
    /** {@code bind(uint8,address)}：拜师写入（sect, master），msg.sender 即徒弟 */
    private static final String SEL_BIND = "0xba688609";

    // endregion

    // region 赏功阁（凌烟阁决奖励体系）selector（官网前端 player-wallet chunk + 本地 keccak，链上实测验证）

    /** {@code previewMiningRights(address)}：views 上帅旗日赏可领预览，返回 (amount, status) 两个字 */
    private static final String SEL_PREVIEW_MINING_RIGHTS = "0x72d0a4c2";
    /** {@code bannerCountOf(address)}：帅旗总数（BannerLedger） */
    private static final String SEL_BANNER_COUNT = "0x90a52645";
    /** {@code activeCountOf(address)}：当前有效帅旗数（BannerLedger）；selector 经 keccak + 链上 eth_call 双验证（2026-12-20） */
    private static final String SEL_ACTIVE_COUNT = "0x89738ca8";
    /** {@code gamesPlayedOnDayOf(address,uint256)}：相对 day 的已打局数（BannerLedger） */
    private static final String SEL_GAMES_PLAYED_ON_DAY = "0x12a73002";
    /** {@code obtainedBannerCountByDayOf(address,uint256)}：相对 day 的获旗数（BannerLedger） */
    private static final String SEL_OBTAINED_BANNER_BY_DAY = "0x846a358e";
    /** {@code dailyStipendAccrual(uint256)}：相对 day 的封赏单份额度（StipendLedger） */
    private static final String SEL_DAILY_STIPEND_ACCRUAL = "0xe17a3cb8";
    /** {@code stipendClaimedDay(address,uint256)}：相对 day 是否已领封赏（StipendLedger） */
    private static final String SEL_STIPEND_CLAIMED_DAY = "0xdcd6aea1";
    /** {@code lineageClaimableOf(address)}：师承奖励可领（LineageLedger，窗口未开返回 0） */
    private static final String SEL_LINEAGE_CLAIMABLE = "0x34a19a74";
    /** {@code sectClaimableOf(address)}：宗门大奖可领（SectLedger） */
    private static final String SEL_SECT_CLAIMABLE = "0x150c4e31";
    /** {@code genesisUtcDay()}：奖励纪元首日（utcDay 基准，相对 day = utcDay - 该值） */
    private static final String SEL_GENESIS_UTC_DAY = "0x2231f19d";

    // endregion

    // region 数据模型

    /**
     * 单地址入场预检快照（一次 {@code previewJoin} 内拉齐的只读状态）。
     *
     * <p>金额单位都是 wei（18 位小数）；构造即全部给默认值，
     * 查询失败时保留默认值而不是抛异常，避免一个字段异常拖垮整行展示。</p>
     */
    public static class JoinPreview {
        /** 入场费（wei），链上 {@code entryFee()} 现值 */
        public BigInteger entryFee = FuntangConfig.ARENA_ENTRY_FEE;
        /** 当前可用体力（0 = 今日已打满） */
        public BigInteger stamina = BigInteger.ZERO;
        /** 是否还在等待队列中（是则不能再入场） */
        public boolean inQueue;
        /** 是否已参与当前场次（是则不能再入场） */
        public boolean hasJoined;
        /** 合约是否暂停 */
        public boolean paused;
        /** Vesting {@code startTime()}：0 = 游戏未开放；大于当前时间 = 未到开赛时间 */
        public BigInteger vestingStartTime = BigInteger.ZERO;
        /** 钱包 FT 余额（wei） */
        public BigInteger ftBalance = BigInteger.ZERO;
        /** 钱包对 Arena 的 FT 授权额度（wei） */
        public BigInteger ftAllowance = BigInteger.ZERO;
        /** RewardLedger 上可领取的竞技场奖励（wei），可抵入场费 */
        public BigInteger arenaClaimable = BigInteger.ZERO;
        /** 钱包 DAI（Gas 币）余额（wei）；null = 本次未查，不参与入场判定 */
        public BigInteger gasTokenBalance;
        /** 一次入场最坏情况 approve + joinGame 两笔的网络费上限开销（DAI wei），随 gasPrice 口径计算 */
        public BigInteger needGas;
    }

    // endregion

    // region 只读查询

    /** 通用 uint 读：拼 selector + 地址字，取第 0 个字；返回体异常按 0 处理（展示层容错） */
    private static BigInteger callUint(Web3j web3j, String to, String selector, String addrWord) {
        try {
            String hex = TokenContractApi.ethCallRaw(web3j, to, selector + addrWord);
            return TokenContractApi.decodeUint256At(hex, 0);
        } catch (Exception e) {
            Log.d("RPC_ARENA", "callUint[" + selector + "] 失败：" + e.getMessage());
            return BigInteger.ZERO;
        }
    }

    /** 通用 bool 读：第 0 个字非 0 即 true；RPC 失败按 false（保守：不让入） */
    private static boolean callBool(Web3j web3j, String to, String selector, String addrWord) {
        return callUint(web3j, to, selector, addrWord).compareTo(BigInteger.ZERO) != 0;
    }

    /** {@code entryFee()}：入场费（wei），查询失败回退配置常量 */
    public static BigInteger callEntryFee(Web3j web3j) {
        try {
            String hex = TokenContractApi.ethCallRaw(web3j, FuntangConfig.ARENA_ADDR, SEL_ENTRY_FEE);
            return TokenContractApi.decodeUint256At(hex, 0);
        } catch (Exception e) {
            return FuntangConfig.ARENA_ENTRY_FEE;
        }
    }

    /** {@code getStamina(address)}：当前可用体力；RPC 失败按 0（保守：跳过该号） */
    public static BigInteger callStamina(Web3j web3j, String playerAddr) {
        return callUint(web3j, FuntangConfig.ARENA_ADDR, SEL_GET_STAMINA,
                TokenContractApi.addrWord(playerAddr));
    }

    /** {@code inQueue(address)}：是否还在等待队列 */
    public static boolean callInQueue(Web3j web3j, String playerAddr) {
        return callBool(web3j, FuntangConfig.ARENA_ADDR, SEL_IN_QUEUE,
                TokenContractApi.addrWord(playerAddr));
    }

    /** {@code hasJoined(address)}：是否已参与当前场次 */
    public static boolean callHasJoined(Web3j web3j, String playerAddr) {
        return callBool(web3j, FuntangConfig.ARENA_ADDR, SEL_HAS_JOINED,
                TokenContractApi.addrWord(playerAddr));
    }

    /** {@code paused()}：合约是否暂停 */
    public static boolean callPaused(Web3j web3j) {
        return callBool(web3j, FuntangConfig.ARENA_ADDR, SEL_PAUSED, "");
    }

    /** {@code getWaitingCount()}：等待队列当前人数 */
    public static BigInteger callWaitingCount(Web3j web3j) {
        return callUint(web3j, FuntangConfig.ARENA_ADDR, SEL_WAITING_COUNT, "");
    }

    /** {@code currentGameId()}：当前场次号 */
    public static BigInteger callCurrentGameId(Web3j web3j) {
        return callUint(web3j, FuntangConfig.ARENA_ADDR, SEL_CURRENT_GAME_ID, "");
    }

    /** Vesting {@code startTime()}：0 = 游戏未开放；查询失败按 0（保守：不让入） */
    public static BigInteger callVestingStartTime(Web3j web3j) {
        return callUint(web3j, FuntangConfig.VESTING_ADDR, SEL_VESTING_START_TIME, "");
    }

    /** RewardLedger {@code arenaClaimableOf(address)}：该号可领取的竞技场奖励（wei）；RPC 失败按 0 */
    public static BigInteger callArenaClaimable(Web3j web3j, String playerAddr) {
        return callUint(web3j, FuntangConfig.REWARD_LEDGER_ADDR, SEL_ARENA_CLAIMABLE,
                TokenContractApi.addrWord(playerAddr));
    }

    /**
     * RewardLedger {@code arenaClaimableOf(address)} 严格版：查询失败直接抛异常。
     *
     * <p>与 {@link #callArenaClaimable} 的分工：容错版把失败当 0（预检口径「宁可少打不可错打」），
     * 领取任务需要区分「真的没奖励」与「没查到」（查询失败要留失败档案），用本版让失败显式浮出。</p>
     */
    public static BigInteger callArenaClaimableStrict(Web3j web3j, String playerAddr) throws Exception {
        return TokenContractApi.decodeUint256At(
                TokenContractApi.ethCallRaw(web3j, FuntangConfig.REWARD_LEDGER_ADDR,
                        SEL_ARENA_CLAIMABLE + TokenContractApi.addrWord(playerAddr)), 0);
    }

    // region 赏功阁只读查询（全部容错：RPC 失败按 0，与 callUint 同口径）

    /** 帅旗日赏可领（{@code previewMiningRights} 第 0 字，wei）；RPC 失败按 0 */
    public static BigInteger callMiningRights(Web3j web3j, String playerAddr) {
        return callUint(web3j, FuntangConfig.VIEWS_ADDR, SEL_PREVIEW_MINING_RIGHTS,
                TokenContractApi.addrWord(playerAddr));
    }

    /** 帅旗总数（{@code bannerCountOf}）；RPC 失败按 0 */
    public static BigInteger callBannerCount(Web3j web3j, String playerAddr) {
        return callUint(web3j, FuntangConfig.BANNER_LEDGER_ADDR, SEL_BANNER_COUNT,
                TokenContractApi.addrWord(playerAddr));
    }

    /** 当前有效帅旗数（{@code activeCountOf}）：与累计 {@code bannerCountOf} 对照，帅旗被化掉/失效后有效数会小于累计；RPC 失败按 0 */
    public static BigInteger callBannerActiveCount(Web3j web3j, String playerAddr) {
        return callUint(web3j, FuntangConfig.BANNER_LEDGER_ADDR, SEL_ACTIVE_COUNT,
                TokenContractApi.addrWord(playerAddr));
    }

    /** 相对 day 的已打局数（{@code gamesPlayedOnDayOf}）；RPC 失败按 0 */
    public static BigInteger callGamesPlayedOnDay(Web3j web3j, String playerAddr, long relDay) {
        return callUint(web3j, FuntangConfig.BANNER_LEDGER_ADDR, SEL_GAMES_PLAYED_ON_DAY,
                TokenContractApi.addrWord(playerAddr)
                        + TokenContractApi.wordHex(BigInteger.valueOf(Math.max(relDay, 0))));
    }

    /** 相对 day 的获旗数（{@code obtainedBannerCountByDayOf}）；RPC 失败按 0 */
    private static BigInteger callObtainedBannerByDay(Web3j web3j, String playerAddr, long relDay) {
        return callUint(web3j, FuntangConfig.BANNER_LEDGER_ADDR, SEL_OBTAINED_BANNER_BY_DAY,
                TokenContractApi.addrWord(playerAddr)
                        + TokenContractApi.wordHex(BigInteger.valueOf(relDay)));
    }

    /** 相对 day 的封赏单份额度（{@code dailyStipendAccrual}）；RPC 失败按 0 */
    private static BigInteger callDailyStipendAccrual(Web3j web3j, long relDay) {
        return callUint(web3j, FuntangConfig.STIPEND_LEDGER_ADDR, SEL_DAILY_STIPEND_ACCRUAL,
                TokenContractApi.wordHex(BigInteger.valueOf(relDay)));
    }

    /** 相对 day 是否已领封赏（{@code stipendClaimedDay}）；RPC 失败按 0（未领） */
    private static BigInteger callStipendClaimedDay(Web3j web3j, String playerAddr, long relDay) {
        return callUint(web3j, FuntangConfig.STIPEND_LEDGER_ADDR, SEL_STIPEND_CLAIMED_DAY,
                TokenContractApi.addrWord(playerAddr)
                        + TokenContractApi.wordHex(BigInteger.valueOf(relDay)));
    }

    /** 师承奖励可领（{@code lineageClaimableOf}，窗口未开返回 0）；RPC 失败按 0 */
    public static BigInteger callLineageClaimable(Web3j web3j, String playerAddr) {
        return callUint(web3j, FuntangConfig.LINEAGE_LEDGER_ADDR, SEL_LINEAGE_CLAIMABLE,
                TokenContractApi.addrWord(playerAddr));
    }

    /** 宗门大奖可领（{@code sectClaimableOf}）；RPC 失败按 0 */
    public static BigInteger callSectClaimable(Web3j web3j, String playerAddr) {
        return callUint(web3j, FuntangConfig.SECT_LEDGER_ADDR, SEL_SECT_CLAIMABLE,
                TokenContractApi.addrWord(playerAddr));
    }

    /** 奖励纪元首日 utcDay（{@code genesisUtcDay}）；RPC 失败按 0（上层以相对 day 最大钳位兜底） */
    public static BigInteger callGenesisUtcDay(Web3j web3j) {
        return callUint(web3j, FuntangConfig.ARENA_ADDR, SEL_GENESIS_UTC_DAY, "");
    }

    // region 师承登记只读查询（LineageRegistry，全部容错）

    /** 零地址常量：{@code masterOf} 查询失败或该号未拜师时返回它 */
    public static final String ZERO_ADDR = "0x0000000000000000000000000000000000000000";

    /** {@code masterOf(address)}：该号师父地址；RPC 失败或未拜师返回 {@link #ZERO_ADDR} */
    public static String callMasterOf(Web3j web3j, String playerAddr) {
        try {
            String hex = TokenContractApi.ethCallRaw(web3j, FuntangConfig.LINEAGE_REGISTRY_ADDR,
                    SEL_MASTER_OF + TokenContractApi.addrWord(playerAddr));
            String clean = Numeric.cleanHexPrefix(hex == null ? "" : hex);
            if (clean.length() < 64) return ZERO_ADDR;
            return "0x" + clean.substring(24);
        } catch (Exception e) {
            Log.d("RPC_ARENA", "masterOf 失败：" + e.getMessage());
            return ZERO_ADDR;
        }
    }

    /** {@code sectOf(address)}：该号门派（uint8，0=未入门）；RPC 失败按 0 */
    public static BigInteger callSectOf(Web3j web3j, String playerAddr) {
        return callUint(web3j, FuntangConfig.LINEAGE_REGISTRY_ADDR, SEL_SECT_OF,
                TokenContractApi.addrWord(playerAddr));
    }

    /** {@code apprenticeCount(address)}：该师父已收徒弟数；RPC 失败按 0 */
    public static BigInteger callApprenticeCount(Web3j web3j, String masterAddr) {
        return callUint(web3j, FuntangConfig.LINEAGE_REGISTRY_ADDR, SEL_APPRENTICE_COUNT,
                TokenContractApi.addrWord(masterAddr));
    }

    /**
     * {@code canBind(address,uint8,address)}：拜师预检（纯只读）。
     *
     * <p>revert（如 self bind / 已拜师 / 门派不符）或返回 false 一律按不可拜处理（保守：不发起写交易）。</p>
     */
    public static boolean callCanBind(Web3j web3j, String apprenticeAddr, int sect, String masterAddr) {
        return callUint(web3j, FuntangConfig.LINEAGE_REGISTRY_ADDR, SEL_CAN_BIND,
                TokenContractApi.addrWord(apprenticeAddr)
                        + TokenContractApi.wordHex(BigInteger.valueOf(sect & 0xFF))
                        + TokenContractApi.addrWord(masterAddr)).compareTo(BigInteger.ZERO) != 0;
    }

    // endregion

    /**
     * 最新区块时间戳（秒）：主界面用它算相对 day = utcDay - genesisUtcDay，
     * 供「今日局数」与「封赏窗口」判定；RPC 失败回退本机时间（展示容错）。
     */
    public static BigInteger callLatestBlockTimestamp(Web3j web3j) {
        try {
            org.web3j.protocol.core.methods.response.EthBlock block = web3j
                    .ethGetBlockByNumber(org.web3j.protocol.core.DefaultBlockParameterName.LATEST, false)
                    .send();
            if (block == null || block.getBlock() == null) return BigInteger.ZERO;
            return block.getBlock().getTimestamp();
        } catch (Exception e) {
            Log.d("RPC_ARENA", "latest block timestamp 失败：" + e.getMessage());
            return BigInteger.ZERO;
        }
    }

    /**
     * 御赐封赏可领（wei）：获旗日 claimDay = relDay - 2 的领取窗口开放，
     * 份额 = 该日获旗数开平方取整（isqrt），金额 = 份额 × 当日单份额度（dailyStipendAccrual）。
     *
     * <p>与官网前端口径一致（An() 的 qualifiedFlags 链）：获旗日与次日都打满 12 局才计入份额；
     * 已领 / 无获旗 / 局数不足 / 当日无额度一律 0。顺序短路：多数账号 2~3 个 RPC 就出 0，
     * 只有真·可领的号才走完 5 个查询。</p>
     *
     * @param relDay 相对 day（utcDay - genesisUtcDay()），调用方按最新块时间戳算好传入
     */
    public static BigInteger callStipendClaimable(Web3j web3j, String playerAddr, long relDay) {
        long claimDay = relDay - 2;
        if (claimDay < 0) return BigInteger.ZERO;
        // 已领过（stipendClaimedDay 非 0）直接 0
        if (callStipendClaimedDay(web3j, playerAddr, claimDay).compareTo(BigInteger.ZERO) != 0) {
            return BigInteger.ZERO;
        }
        // 获旗日没获旗，份额为 0
        BigInteger flags = callObtainedBannerByDay(web3j, playerAddr, claimDay);
        if (flags.compareTo(BigInteger.ZERO) == 0) return BigInteger.ZERO;
        // 获旗日打满 12 局
        BigInteger games0 = callGamesPlayedOnDay(web3j, playerAddr, claimDay);
        if (games0.compareTo(BigInteger.valueOf(FuntangConfig.ARENA_DAILY_STAMINA)) < 0) {
            return BigInteger.ZERO;
        }
        // 次日也打满 12 局（官网 qualifiedFlags 口径）
        BigInteger games1 = callGamesPlayedOnDay(web3j, playerAddr, claimDay + 1);
        if (games1.compareTo(BigInteger.valueOf(FuntangConfig.ARENA_DAILY_STAMINA)) < 0) {
            return BigInteger.ZERO;
        }
        BigInteger accrual = callDailyStipendAccrual(web3j, claimDay);
        if (accrual.compareTo(BigInteger.ZERO) == 0) return BigInteger.ZERO;
        return isqrt(flags).multiply(accrual);
    }

    /** 整数平方根（向下取整）：牛顿迭代，避开 API 24 缺失的 BigInteger.sqrt() */
    private static BigInteger isqrt(BigInteger n) {
        if (n.compareTo(BigInteger.ZERO) <= 0) return BigInteger.ZERO;
        BigInteger x = BigInteger.ONE.shiftLeft((n.bitLength() + 1) / 2);
        while (true) {
            BigInteger y = x.add(n.divide(x)).shiftRight(1);
            if (y.compareTo(x) >= 0) return x;
            x = y;
        }
    }

    // endregion

    /**
     * 单地址入场预检快照：一次拉齐只读状态，供任务层与界面展示复用。
     *
     * <p>只做只读查询、不发交易；任一单项查询失败按保守值处理（体力/余额当 0、入队当 false），
     * 保证「宁可少打不可错打」。gasPrice 顺带现查（DAI 网络费判定用），查不到时
     * DAI 两项留空、{@link #previewJoin} 自动跳过该条，不影响其余判定。</p>
     */
    public static JoinPreview fetchPreview(Web3j web3j, String playerAddr) throws Exception {
        return fetchPreview(web3j, playerAddr, callPaused(web3j), callVestingStartTime(web3j),
                queryGasPriceQuietly(web3j));
    }

    /**
     * 单地址入场预检快照（任务级透传版）：暂停/开赛时间由任务开头查好传入，每号不再重复发 RPC。
     *
     * <p>{@code currentGameId}/{@code waitingCount} 与入场判定无关，不再随快照拉取；
     * 需要时单独调 {@link #callCurrentGameId} / {@link #callWaitingCount}。</p>
     *
     * @param gasPrice 网络费口径（ wei）；非 null 时快照顺带拉 DAI 余额并算好
     *                 {@link #needGasOfJoin}，供 {@link #previewJoin} 判「DAI 网络费不足」；
     *                 null 则跳过 DAI 查询（不参与判定）
     */
    public static JoinPreview fetchPreview(Web3j web3j, String playerAddr,
                                           boolean pausedTask, BigInteger vestingStartTimeTask,
                                           BigInteger gasPrice) throws Exception {
        JoinPreview p = new JoinPreview();
        p.entryFee = callEntryFee(web3j);
        p.stamina = callStamina(web3j, playerAddr);
        p.inQueue = callInQueue(web3j, playerAddr);
        p.hasJoined = callHasJoined(web3j, playerAddr);
        p.paused = pausedTask;
        p.vestingStartTime = vestingStartTimeTask;
        p.ftBalance = TokenContractApi.callTokenBalance(web3j, FuntangConfig.FT_ADDR, playerAddr);
        p.ftAllowance = TokenContractApi.callAllowance(web3j, FuntangConfig.FT_ADDR,
                playerAddr, FuntangConfig.ARENA_ADDR);
        p.arenaClaimable = callArenaClaimable(web3j, playerAddr);
        if (gasPrice != null) {
            p.needGas = needGasOfJoin(gasPrice);
            try {
                p.gasTokenBalance = TokenContractApi.callGasTokenBalance(web3j, playerAddr);
            } catch (Exception e) {
                // 查询失败留空而不是按 0 拦：RPC 抖动时不把「可入场」整屏误标成缺 DAI，
                // 真缺费的号发交易仍有节点拒单与任务失败日志兜底
                Log.d("RPC_ARENA", "DAI 余额查询失败：" + e.getMessage());
            }
        }
        return p;
    }

    /** 一次入场最坏情况两笔（approve + joinGame）的网络费上限开销（DAI wei）：入场任务与主界面共用口径 */
    public static BigInteger needGasOfJoin(BigInteger gasPrice) {
        return FuntangConfig.GAS_LIMIT_JOIN_GAME
                .add(FuntangConfig.GAS_LIMIT_APPROVE).multiply(gasPrice);
    }

    /** 静默取 gasPrice：失败返回 null（只服务预检快照的 DAI 口径，不值得为它拖垮整次查询） */
    private static BigInteger queryGasPriceQuietly(Web3j web3j) {
        try {
            return web3j.ethGasPrice().send().getGasPrice();
        } catch (Exception e) {
            return null;
        }
    }

    // endregion

    // region 入场预检判定

    /**
     * 入场前只读判定：拉取快照 + 判定（{@link #previewJoin(JoinPreview)} 的便利版）。
     *
     * <p>任务层每号已经拉过 {@link #fetchPreview} 时请直接用快照版，避免同一账号重复发一套 RPC。</p>
     *
     * @return null 表示可以入场；否则为不可入场的原因（中文，可直接当提示文案）
     */
    public static String previewJoin(Web3j web3j, String playerAddr) {
        try {
            return previewJoin(fetchPreview(web3j, playerAddr));
        } catch (Exception e) {
            return "预检失败：" + Web3AndroidUtil.safeMessage(e);
        }
    }

    /**
     * 基于已拉好的快照做入场判定（纯本地，不发 RPC）：与官网前端 kn() 同口径的跳过原因链。
     *
     * <p>判定顺序（与合约 revert 顺序不完全一致，但覆盖了全部可预判的失败）：</p>
     * <ol>
     *   <li>合约暂停；</li>
     *   <li>游戏未开放（startTime=0）或未到开赛时间；</li>
     *   <li>已在等待队列 / 已参与当前场次（链上会 revert "Arena: already in queue"）；</li>
     *   <li>体力为 0（今日已打满 12 场）；</li>
     *   <li>FT 余额不足以支付「入场费 − 奖励抵扣」的现金差额；</li>
     *   <li>DAI 网络费不足「approve + joinGame 两笔」的上限开销（仅当快照带
     *       {@code gasTokenBalance}/{@code needGas} 时判定，没查到不拦）。</li>
     * </ol>
     *
     * @return null 表示可以入场；否则为不可入场的原因（中文，可直接当提示文案）
     */
    public static String previewJoin(JoinPreview p) {
        if (p == null) return "预检失败";
        if (p.paused) return "游戏已暂停";
        if (p.vestingStartTime.compareTo(BigInteger.ZERO) == 0) return "游戏未开放";
        long nowSec = System.currentTimeMillis() / 1000L;
        if (p.vestingStartTime.compareTo(BigInteger.valueOf(nowSec)) > 0) return "未到开赛时间";
        if (p.inQueue) return "已在等待队列";
        if (p.hasJoined) return "已参与当前对局";
        if (p.stamina.compareTo(BigInteger.ZERO) == 0) return "今日体力已用完";
        // 奖励先抵入场费（joinGameWithRewards 口径：0 < arenaAmount ≤ entryFee），
        // 余额只需覆盖抵扣后的现金差额
        BigInteger credit = creditOf(p);
        BigInteger cashNeeded = p.entryFee.subtract(credit);
        if (p.ftBalance.compareTo(cashNeeded) < 0) {
            return "FT 余额不足 " + TokenContractApi.fmtToken(cashNeeded)
                    + (credit.signum() > 0 ? "（奖励可抵 " + TokenContractApi.fmtToken(credit) + "）" : "");
        }
        // DAI 网络费（本链 Gas 是 ERC20 DAI）：只在校验过口径的快照上判，缺数据放行不误报
        if (p.gasTokenBalance != null && p.needGas != null
                && p.gasTokenBalance.compareTo(p.needGas) < 0) {
            return "DAI 网络费不足（授权+入场约需 " + TokenContractApi.fmtToken(p.needGas)
                    + " DAI，现有 " + TokenContractApi.fmtToken(p.gasTokenBalance) + " DAI）";
        }
        return null;
    }

    /** 奖励可抵扣的入场费部分 = min(arenaClaimable, entryFee)（joinGameWithRewards 的合法入参区间） */
    public static BigInteger creditOf(JoinPreview p) {
        return p.arenaClaimable.min(p.entryFee);
    }

    // endregion

    // region 业务写入函数

    /**
     * 授权 Arena 合约花掉自己的 FT（{@code approve(address,uint256)} 打 FT 合约）。
     *
     * <p>额度按官网口径一次性给 {@link FuntangConfig#ARENA_APPROVE_AMOUNT}（10000 FT），
     * 一次授权覆盖 100+ 场，避免每场都补授权。必须等本笔回执确认后再发 joinGame——
     * joinGame 内部 {@code transferFrom}，授权没落账必 revert。</p>
     */
    public static TransactionReceipt doApproveArena(Web3j web3j, ECKeyPair ecKeyPair,
                                                     BigInteger nonce, BigInteger gasPrice,
                                                     TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.doApprove(web3j, ecKeyPair, FuntangConfig.FT_ADDR,
                FuntangConfig.ARENA_ADDR, FuntangConfig.ARENA_APPROVE_AMOUNT, nonce, gasPrice, hook);
    }

    /** 授权 Arena 的便捷重载（不需要崩溃恢复落盘） */
    public static TransactionReceipt doApproveArena(Web3j web3j, ECKeyPair ecKeyPair,
                                                     BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doApproveArena(web3j, ecKeyPair, nonce, gasPrice, null);
    }

    /**
     * 入场（{@code joinGame()}，无参）：入场费由合约内部从 FT 授权额度扣（transferFrom）。
     *
     * <p>gas 上限取 {@link FuntangConfig#GAS_LIMIT_JOIN_GAME}（2.4M）：入场会顺带结算
     * 上一局（MAX_AUTO_SETTLE=1），gas 波动大，官网前端同样按 2.4M 保底。</p>
     */
    public static TransactionReceipt doJoinGame(Web3j web3j, ECKeyPair ecKeyPair,
                                                 BigInteger nonce, BigInteger gasPrice,
                                                 TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_JOIN_GAME, FuntangConfig.ARENA_ADDR, SEL_JOIN_GAME, hook);
    }

    /** 入场的便捷重载（不需要崩溃恢复落盘） */
    public static TransactionReceipt doJoinGame(Web3j web3j, ECKeyPair ecKeyPair,
                                                 BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doJoinGame(web3j, ecKeyPair, nonce, gasPrice, null);
    }

    /**
     * 带奖励入场（{@code joinGameWithRewards(uint256)}）：先用 arenaAmount 的竞技奖励抵入场费，
     * 不足部分再从 FT 授权额度扣。
     *
     * <p>合约侧硬约束：{@code 0 < arenaAmount ≤ entryFee}，越界 revert
     * "Arena: invalid arena amount"（链上实测）。任务层请传
     * {@code creditOf(preview) = min(arenaClaimable, entryFee)}。</p>
     */
    public static TransactionReceipt doJoinGameWithRewards(Web3j web3j, ECKeyPair ecKeyPair,
                                                            BigInteger arenaAmount,
                                                            BigInteger nonce, BigInteger gasPrice,
                                                            TokenContractApi.PreBroadcastHook hook) throws Exception {
        String data = SEL_JOIN_GAME_WITH_REWARDS + TokenContractApi.wordHex(arenaAmount);
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_JOIN_GAME, FuntangConfig.ARENA_ADDR, data, hook);
    }

    /**
     * 领取竞技场奖励（{@code claimArenaRewards()}，无参，打 RewardLedger）：
     * 可领金额全部进入该号钱包（FT）。
     *
     * <p>链上实测：claimable=0 时调用也不 revert（幂等空转），但会白烧 gas，
     * 所以批量任务先查 {@link #callArenaClaimable} 只对 >0 的号发交易。</p>
     */
    public static TransactionReceipt doClaimArenaRewards(Web3j web3j, ECKeyPair ecKeyPair,
                                                           BigInteger nonce, BigInteger gasPrice,
                                                           TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_CLAIM_ARENA, FuntangConfig.REWARD_LEDGER_ADDR,
                SEL_CLAIM_ARENA_REWARDS, hook);
    }

    /** 领取竞技场奖励的便捷重载（不需要崩溃恢复落盘） */
    public static TransactionReceipt doClaimArenaRewards(Web3j web3j, ECKeyPair ecKeyPair,
                                                           BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doClaimArenaRewards(web3j, ecKeyPair, nonce, gasPrice, null);
    }

    /**
     * 领取帅旗日赏（{@code claimMiningRights()}，无参，打 BannerLedger）：可领金额全部进该号钱包。
     *
     * <p>gas 复用 {@link FuntangConfig#GAS_LIMIT_CLAIM_ARENA}（200k，无参领取充裕）；
     * 批量任务先查 {@link #callMiningRights} 只对 &gt;0 的号发交易，避免白烧 gas。</p>
     */
    public static TransactionReceipt doClaimMiningRights(Web3j web3j, ECKeyPair ecKeyPair,
                                                          BigInteger nonce, BigInteger gasPrice,
                                                          TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_CLAIM_ARENA, FuntangConfig.BANNER_LEDGER_ADDR,
                SEL_CLAIM_MINING_RIGHTS, hook);
    }

    /** 领取帅旗日赏的便捷重载 */
    public static TransactionReceipt doClaimMiningRights(Web3j web3j, ECKeyPair ecKeyPair,
                                                          BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doClaimMiningRights(web3j, ecKeyPair, nonce, gasPrice, null);
    }

    /** 领取师承奖励（{@code claimLineageRewards()}，无参，打 LineageLedger，周四窗口） */
    public static TransactionReceipt doClaimLineageRewards(Web3j web3j, ECKeyPair ecKeyPair,
                                                            BigInteger nonce, BigInteger gasPrice,
                                                            TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_CLAIM_ARENA, FuntangConfig.LINEAGE_LEDGER_ADDR,
                SEL_CLAIM_LINEAGE_REWARDS, hook);
    }

    /** 领取师承奖励的便捷重载 */
    public static TransactionReceipt doClaimLineageRewards(Web3j web3j, ECKeyPair ecKeyPair,
                                                            BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doClaimLineageRewards(web3j, ecKeyPair, nonce, gasPrice, null);
    }

    /** 领取御赐封赏（{@code claimStipend()}，无参，打 StipendLedger，周四窗口） */
    public static TransactionReceipt doClaimStipend(Web3j web3j, ECKeyPair ecKeyPair,
                                                     BigInteger nonce, BigInteger gasPrice,
                                                     TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_CLAIM_ARENA, FuntangConfig.STIPEND_LEDGER_ADDR,
                SEL_CLAIM_STIPEND, hook);
    }

    /** 领取御赐封赏的便捷重载 */
    public static TransactionReceipt doClaimStipend(Web3j web3j, ECKeyPair ecKeyPair,
                                                     BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doClaimStipend(web3j, ecKeyPair, nonce, gasPrice, null);
    }

    /** 领取宗门大奖（{@code claimSectRewards()}，无参，打 SectLedger，需当主帅拿旗） */
    public static TransactionReceipt doClaimSectRewards(Web3j web3j, ECKeyPair ecKeyPair,
                                                         BigInteger nonce, BigInteger gasPrice,
                                                         TokenContractApi.PreBroadcastHook hook) throws Exception {
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_CLAIM_ARENA, FuntangConfig.SECT_LEDGER_ADDR,
                SEL_CLAIM_SECT_REWARDS, hook);
    }

    /** 领取宗门大奖的便捷重载 */
    public static TransactionReceipt doClaimSectRewards(Web3j web3j, ECKeyPair ecKeyPair,
                                                         BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doClaimSectRewards(web3j, ecKeyPair, nonce, gasPrice, null);
    }

    /**
     * 拜师（{@code bind(uint8,address)}，打 LineageRegistry）：msg.sender 为徒弟，传门派 sect 与师父 master。
     *
     * <p>gas 复用 {@link FuntangConfig#GAS_LIMIT_CLAIM_ARENA}（200k）。任务层应先调
     * {@link #callCanBind} 预检通过再发本交易，否则只会 revert 白烧 gas。</p>
     */
    public static TransactionReceipt doLineageBind(Web3j web3j, ECKeyPair ecKeyPair, int sect, String masterAddr,
                                                   BigInteger nonce, BigInteger gasPrice,
                                                   TokenContractApi.PreBroadcastHook hook) throws Exception {
        String data = SEL_BIND + TokenContractApi.wordHex(BigInteger.valueOf(sect & 0xFF))
                + TokenContractApi.addrWord(masterAddr);
        return TokenContractApi.sendRawTxAndWaitReceipt(web3j, ecKeyPair, nonce, gasPrice,
                FuntangConfig.GAS_LIMIT_CLAIM_ARENA, FuntangConfig.LINEAGE_REGISTRY_ADDR, data, hook);
    }

    /** 拜师的便捷重载（不需要崩溃恢复落盘） */
    public static TransactionReceipt doLineageBind(Web3j web3j, ECKeyPair ecKeyPair, int sect, String masterAddr,
                                                   BigInteger nonce, BigInteger gasPrice) throws Exception {
        return doLineageBind(web3j, ecKeyPair, sect, masterAddr, nonce, gasPrice, null);
    }

    // endregion
}
