package com.dt.model;

import android.content.Context;
import android.content.SharedPreferences;

import com.dt.manager.AppPrefs;

import java.math.BigInteger;

/**
 * 全局配置中心：链上常量、RPC 节点、交易参数，以及用户可持久化的几项配置。
 *
 * <p>面向 funtang.gg（凌烟阁决）与共建合约（FuntangCoBuild）。分层：</p>
 * <ul>
 *   <li>编译期常量：节点、合约地址、链 ID、共建参数、超时与重试；
 *   数值口径必须与共建合约保持一致，改合约就要同步这里。</li>
 *   <li>静态可变字段：自动清理、日志保留、共建份数等，通过 {@link #loadConfig} / {@link #saveConfig}
 *   在 SharedPreferences 与内存之间同步，页面直接读写这两个静态字段。</li>
 * </ul>
 *
 * <p>使用注意：带 {@code volatile} 的字段会被任务线程与 UI 线程共享；
 * 其余静态配置字段只在主线程改、后台线程读，不做额外同步。</p>
 */
public class FuntangConfig {

    // region 网络与链上地址

    /** 三个 RPC 节点：按顺序轮换 + 熔断，单节点宕机不会让整批任务停摆 */
    public static final String[] RPC_URLS = {
            "https://rpc.anubispace.org",
            "https://rpc1.anubispace.org",
            "https://rpc2.anubispace.org",
    };
    /** 兼容旧字段，始终指向首个节点。业务代码请改用 RPC_URLS + Web3AndroidUtil.rotateWeb3j() */
    public static final String RPC_URL = RPC_URLS[0];

    /** 区块浏览器（Anubis Blockscout）：日志/详情页跳转用 */
    public static final String BROWSER_URL = "https://browser.anubispace.org";

    /**
     * 共建合约（FuntangCoBuild）地址：forgeStatus / quote / forge 都打这个地址。
     * 地址取自官网前端 funding.js（funtang.gg），并经链上 eth_call 实测验证
     * （forgeStatus 返回一期已满、contributorCount=889，与官网一致）。
     */
    public static final String FORGE_ADDR = "0xffd94a765ff1067813d8714f651bceb744cf1111";

    /**
     * Funtang Token（FT）合约地址：官网游戏「凌烟阁决」的赏金代币，ERC-20、18 位精度。
     * 地址取自官网前端 chunk-CO3I3UPU.js（funtang.gg），并经链上 eth_call 实测验证
     * （arena.token() → 本地址）。旧合约 0xfffaef96... 已废弃，别再回退。
     */
    public static final String FT_ADDR = "0xfff115a7a3c811108ec4e1a7d2272a5e862e1111";

    // endregion

    // region 竞技场（凌烟阁决）常量（与 Arena 合约对齐，链上实测口径）

    /**
     * 竞技场合约（凌烟阁决 Arena）地址：joinGame / getStamina / waitingQueue 都打这个地址。
     * 地址取自官网前端 chunk-CO3I3UPU.js，并经链上 eth_call 实测验证（entryFee=90 FT、DAILY_STAMINA=12）。
     */
    public static final String ARENA_ADDR = "0xff39bf97df2c382c967adb80356d516247441111";

    /**
     * Vesting 合约地址：入场预检用它的 {@code startTime()} 判定游戏是否已开赛
     * （arena.vesting() 链上回读实证 → 本地址）。
     */
    public static final String VESTING_ADDR = "0xff16531051a0d5f0b708fd23734908d9c4f81111";

    /**
     * 竞技场奖励账本（RewardLedger）地址：领取与奖励抵扣都打这个地址
     * （arena.rewardLedger() 链上回读实证 → 本地址）。
     *
     * <p>{@code claimArenaRewards()}（无参，selector 0x825d2b00）在该账本上执行；
     * 可领金额查 {@code arenaClaimableOf(address)}（selector 0x5b5079e3）。</p>
     */
    public static final String REWARD_LEDGER_ADDR = "0xff17aacc42ba090486e4dd015460f9e3554b1111";

    /**
     * 入场费（90 FT，18 位小数）。链上真实值以 {@code entryFee()} 为准，
     * 本常量仅用于界面提示与文档，预检判定一律读链上。
     */
    public static final BigInteger ARENA_ENTRY_FEE = BigInteger.valueOf(90).multiply(BigInteger.TEN.pow(18));

    /**
     * 一次性授权额度（10000 FT）：官网前端 approve 同款口径，
     * 一次授权即可覆盖 100+ 场入场费，避免每场都补授权。
     */
    public static final BigInteger ARENA_APPROVE_AMOUNT = BigInteger.valueOf(10000).multiply(BigInteger.TEN.pow(18));

    /** 每日体力上限（参考值，链上 DAILY_STAMINA=12；真实判定读 getStamina(address)） */
    public static final int ARENA_DAILY_STAMINA = 12;

    // endregion

    // region 赏功阁（凌烟阁决奖励体系）常量（地址取自官网前端 player-wallet chunk，链上 eth_call 实测验证）

    /**
     * 竞技场视图合约（views）：帅旗预览 {@code previewMiningRights(address)} /
     * {@code previewBannerProgress(address,offset,limit)}、宗门奖池 {@code getSectPrizePool()}
     * 都打这个地址（arena.views() 链上回读实证 → 本地址）。
     */
    public static final String VIEWS_ADDR = "0xff32dbea9d475a7daec1c183b659d760fb0f1111";

    /** 帅旗账本（BannerLedger）：bannerCountOf / activeCountOf / gamesPlayedOnDayOf / obtainedBannerCountByDayOf */
    public static final String BANNER_LEDGER_ADDR = "0xff198582fcc450e781440d916ee0c0e9baaf1111";

    /** 御赐封赏账本（StipendLedger）：claimStipend() / stipendPool / potRemaining(day) / dailyStipendAccrual */
    public static final String STIPEND_LEDGER_ADDR = "0xff2611f29b5638abe2b6e4ceef2e5789b8441111";

    /** 宗门大奖账本（SectLedger）：sectClaimableOf(address) / sectPrizePool */
    public static final String SECT_LEDGER_ADDR = "0xff1a9886c0d4c6abdb1650a74cf7d926e4e91111";

    /** 师承账本（LineageLedger）：lineageClaimableOf(address) / pendingLineageOf / lineagePeriod */
    public static final String LINEAGE_LEDGER_ADDR = "0xff1fed9863ecb604ac5c93237e7d1c131ab71111";

    /** 师承登记（LineageRegistry）：masterOf(address) / sectOf(address) / apprenticeCount(address) */
    public static final String LINEAGE_REGISTRY_ADDR = "0xff1aa4615ce1bfde2ccdc3d32d65622db5f51111";

    /** 财库（Treasury）：availableMiningRights() 等只读统计 */
    public static final String TREASURY_ADDR = "0xff34bbddd60630389f7381024d94e35808761111";

    // endregion

    // region Gas limit

    /** 标准 ERC20 transfer（批量转账、支付方入账等场景） */
    public static final BigInteger GAS_LIMIT_ERC20_TRANSFER = BigInteger.valueOf(100000);
    /** ERC20 approve（授权共建合约花 fLGNS）：消耗与额度无关，固定 10 万留余量 */
    public static final BigInteger GAS_LIMIT_APPROVE = BigInteger.valueOf(100000);
    /**
     * 共建 forge(uint256) 的 gas 上限：一笔 transferFrom + 多格 mapping 写入与事件，
     * 参照同链 forge 类写入按 500k 留足余量；gasLimit 只是上限，实际按 gasUsed 扣费。
     */
    public static final BigInteger GAS_LIMIT_FORGE = BigInteger.valueOf(500000);
    /** 补 Gas 走 GAS_TOKEN 的 transfer：实测 gasUsed ≈ 34,768，留一倍余量防 OOG */
    public static final BigInteger GAS_LIMIT_GAS_TOKEN_TRANSFER = BigInteger.valueOf(80000);
    /**
     * 竞技场 joinGame 的 gas 上限：入场会顺带结算上一局（MAX_AUTO_SETTLE=1），
     * 官网前端估算保底 2.4M、上限 16.7M，这里取官网保底值做固定上限
     * （dtClient 全链路固定 gasLimit 不估算，估算在部分 RPC 上会直接 revert）。
     */
    public static final BigInteger GAS_LIMIT_JOIN_GAME = BigInteger.valueOf(2400000);
    /**
     * 领取竞技场奖励（claimArenaRewards）的 gas 上限：链上估算 ≈55k（纯记账+转账），
     * 取 20 万留 3 倍余量；gasLimit 只是上限，实际按 gasUsed 扣费。
     */
    public static final BigInteger GAS_LIMIT_CLAIM_ARENA = BigInteger.valueOf(200000);
    /**
     * 领取共建释放（Vesting claim()）的 gas 上限：同为「记账+代币转账」形态，
     * 与 claimArenaRewards 同取 20 万留余量；gasLimit 只是上限，实际按 gasUsed 扣费。
     */
    public static final BigInteger GAS_LIMIT_CLAIM_VESTING = BigInteger.valueOf(200000);

    // endregion

    /**
     * fLGNS 代币地址：共建出资使用的代币（合约 {@code flgns()} 链上回读实证，
     * selector 0x73487842 → 本地址），与武林生态同源，18 位精度。
     */
    public static final String FLGNS_ADDR = "0xffffbe730e2cde54d8928d36f547e41deb66aaaa";

    /**
     * Gas 币：本链的手续费是一枚 ERC20（Dai Stablecoin）。
     *
     * <p>eth_getBalance 与它的 balanceOf 完全相等，但原生 value 转账会被节点按「余额不足」拒绝，
     * 所以补 Gas 只能给它做 transfer。</p>
     */
    public static final String GAS_TOKEN_ADDR = "0x83fd06F0846d9D90B3016bF670Efe2E0B11cDe14";

    /** 链 ID：签交易时写进 EIP-155，防跨链重放；pending 恢复时也用它校验是否同一条链 */
    public static final long CHAIN_ID = 6714L;

    // endregion

    // region 调试开关与地址池

    /**
     * 调试展示开关（发版前必须置为 false）。
     *
     * <p>开启后：主界面列表不再按私钥数量出数，而是把下面的地址池全部列出（按分组平分），
     * 只改内存不写库，私钥管理页与批量任务仍用真实私钥。仅用于看界面效果。</p>
     */
    public static final boolean DEBUG_FIXED_ADDR_ENABLE = false;
    /**
     * 调试展示地址池：每条地址都作为主界面的一行，按分组顺序平分到各分组。
     *
     * <p><b>这批地址没有任何一条的私钥</b>，只能用于展示与统计；
     * 写操作不经过本池，批量任务的入参走 {@code getEnabledKeyItems()}（真实清单）。</p>
     */
    public static final String[] DEBUG_FIXED_ADDRs = {
            "0x33A8616B358bb238263896b9d8bFA715aa0F2736"
    };

    /**
     * 是否属于调试展示地址池。调试地址只用于界面展示，真实转账前用它做护栏，
     * 防止地址池里的地址被当成收款方。
     */
    public static boolean isDebugAddr(String addr) {
        if (addr == null || addr.isEmpty() || DEBUG_FIXED_ADDRs == null) return false;
        for (String d : DEBUG_FIXED_ADDRs) {
            if (d != null && addr.equalsIgnoreCase(d)) return true;
        }
        return false;
    }

    // endregion

    // region 共建合约常量（与 FuntangCoBuild 对齐，链上实测口径）

    /** 共建单笔步进 100 * 10^18（合约 step）：出资额必须是它的整数倍 */
    public static final BigInteger FORGE_STEP = BigInteger.valueOf(100).multiply(BigInteger.TEN.pow(18));
    /** 共建单笔最低 500 fLGNS（合约 minNext 下限口径） */
    public static final BigInteger FORGE_MIN = BigInteger.valueOf(500).multiply(BigInteger.TEN.pow(18));
    /** 一期单笔上限 5000 fLGNS（合约 ABOVE_FIRST_MAX 判定） */
    public static final BigInteger FORGE_FIRST_MAX = BigInteger.valueOf(5000).multiply(BigInteger.TEN.pow(18));
    /** 一期总额度 300 万 fLGNS（当前已满，remaining=0） */
    public static final BigInteger FORGE_FIRST_QUOTA =
            BigInteger.valueOf(3_000_000).multiply(BigInteger.TEN.pow(18));
    /** 二期总额度 1000 万 fLGNS */
    public static final BigInteger FORGE_SECOND_QUOTA =
            BigInteger.valueOf(10_000_000).multiply(BigInteger.TEN.pow(18));

    /** 批量共建每号默认份数（份 = {@link #FORGE_STEP}，5 份即 500 fLGNS，正好踩最低线） */
    public static final int DEFAULT_FORGE_UNITS = 5;
    /** 批量共建每号份数上限（一期单笔上限 5000 = 50 份） */
    public static final int MAX_FORGE_UNITS = 50;

    // endregion

    // region 超时与重试

    /** 交易回执最大等待秒：超过仍未出块则按 pending 处理，交给恢复流程判断 */
    public static final int TX_TIMEOUT_SEC = 180;
    /** 回执轮询间隔毫秒：过密会打满节点，过疏又拉长单笔耗时 */
    public static final long TX_WAIT_POLL_MS = 1200L;
    /** 单次 RPC 调用（eth_call/eth_getTransactionReceipt）超时秒 */
    public static final int RPC_CALL_TIMEOUT_SEC = 10;
    /** 建立连接超时秒：节点宕机时能尽快切到下一个 */
    public static final int RPC_DIAL_TIMEOUT_SEC = 8;
    /** 业务调用最大重试次数 = 节点数 * 2：保证每个节点至少被轮到一次半 */
    public static final int RPC_MAX_RETRY = RPC_URLS.length * 2;

    // endregion

    // region 查询分片与护栏

    /** 整批 gas 上限护栏：预估 gas 超过区块 gasLimit * 该比例 → 拒发 */
    public static final int BLOCK_GAS_LIMIT_MARGIN_PCT = 85;

    /** 批量查询单批切片大小：一次并发里打包多少个账号的查询 */
    public static final int BATCH_CALL_SIZE = 80;

    /**
     * 主界面统计的分片大小：每片回来就回填一次界面（地址多时不必等全部查完才出数）。
     *
     * <p>取 10：手机首屏大概就能看到 5~10 行，一片正好盖住「看得见的范围」；
     * OkHttp 默认 5 连接/host，10 = 2 个波次，不浪费也不抢队。</p>
     */
    public static final int STATS_CHUNK_SIZE = 10;

    // endregion

    // region 会话与 pending

    /**
     * 空闲自动上锁秒（默认 4 小时）：到期后 {@code AppGlobal} 会把会话置空，要求重新输入密码。
     *
     * <p>口径是「最后一次触摸 / 切回前台 / 解密操作距今多久」，不是「App 是否还开着」。
     * 页面层的触摸续期已统一收口到 {@code BaseActivity}。</p>
     */
    public static final long IDLE_LOCK_SEC = 4 * 60 * 60L;

    /** Pending 状态超过该时长仍未回执，且账户当前 nonce > 记录 nonce → 判为 nonce-consumed */
    public static final long PENDING_STALE_SEC = 5 * 60L;

    // endregion

    // region 批量转账配置

    /**
     * 批量转账分配方式：按收益比例（把支付方余额当 100% 拆开）。
     * 也是出厂默认值，与旧版行为一致。
     */
    public static final int TRANSFER_MODE_RATIO = 0;
    /** 批量转账分配方式：按收益数额（每个收款方固定拿填好的代币枚数） */
    public static final int TRANSFER_MODE_AMOUNT = 1;
    /** 批量转账分配方式的出厂默认值：按收益比例 */
    public static final int DEFAULT_TRANSFER_MODE = TRANSFER_MODE_RATIO;
    /** 批量转账分配方式的最大索引（越界保护用，与 arrays.xml 的 transfer_mode_array 项数对应） */
    public static final int TRANSFER_MODE_MAX = TRANSFER_MODE_AMOUNT;

    // endregion

    // region 批量充值 / 归集配置

    /** 批量充值 FT 目标出厂默认（枚）：按 {@link #ARENA_ENTRY_FEE}=90 FT 向上取整留余量 */
    public static final String DEFAULT_FUND_TARGET = "100";
    /** 归集阈值出厂默认（枚）：支付方 FT 余额超过它的部分归集到主接收方 */
    public static final String DEFAULT_COLLECT_THRESHOLD = "100";

    /** 批量充值（FT）每号目标金额，单位枚；行内补「目标−当前余额」的差额，非法值在 loadConfig 回默认 */
    public static String fundTarget = DEFAULT_FUND_TARGET;
    /** 归集阈值，单位枚；非正或格式非法在 loadConfig 回默认 */
    public static String collectThreshold = DEFAULT_COLLECT_THRESHOLD;

    // endregion

    // region 用户配置（内存镜像，与 SP 同步）

    /** 私钥自动清除总开关：到期待清除时启动即清空全部私钥，默认关闭 */
    public static boolean autoClearEnable = false;
    /** 私钥清除间隔数值，与 unitIndex 组成「N 分钟/小时/天」 */
    public static int autoClearIntervalValue = 1; // 默认1
    /** 间隔单位：0=分钟，1=小时，2=天 */
    public static int autoClearIntervalUnitIndex = 1; // 0=分钟,1=小时,2=天

    /**
     * 批量共建每号出资额的份数（份 = 100 fLGNS）：批量共建任务按它算金额，
     * 越界在 {@code loadConfig} 里夹回 [{@link #DEFAULT_FORGE_UNITS}, {@link #MAX_FORGE_UNITS}] 区间下限。
     */
    public static int forgeUnits = DEFAULT_FORGE_UNITS;

    /**
     * 批量转账的分配方式：{@link #TRANSFER_MODE_RATIO} 按比例，{@link #TRANSFER_MODE_AMOUNT} 按数额。
     *
     * <p>只影响批量转账页把哪个字段当分配依据（收款方的比例还是数额），两个值都存在库里，
     * 切模式不会丢另一边已填的数据。</p>
     */
    public static int transferMode = DEFAULT_TRANSFER_MODE;

    /**
     * 日志自动清除（独立开关：只删除早于间隔的旧记录，保留最近数据）。
     * 默认启用 + 默认保留 1 天：日志只留最近一天，数据库不会无限膨胀。
     */
    public static boolean logClearEnable = true;
    /** 日志保留间隔数值，与 unitIndex 组成「N 分钟/小时/天」 */
    public static int logClearIntervalValue = 1;
    /** 日志保留单位：0=分钟，1=小时，2=天 */
    public static int logClearIntervalUnitIndex = 2; // 0=分钟,1=小时,2=天

    // endregion

    // region 配置读写

    /**
     * 把内存里的用户配置落盘（一次性写入）。
     * 只存用户可选项，不碰链上常量与调试开关。
     */
    public static void saveConfig(Context context) {
        SharedPreferences sp = AppPrefs.get(context);
        SharedPreferences.Editor editor = sp.edit();

        editor.putBoolean("auto_clear_enable", autoClearEnable);
        editor.putInt("auto_clear_interval_value", autoClearIntervalValue);
        editor.putInt("auto_clear_interval_unit_index", autoClearIntervalUnitIndex);
        editor.putInt("forge_units", forgeUnits);
        editor.putInt("transfer_mode", transferMode);
        editor.putString("fund_target", fundTarget);
        editor.putString("collect_threshold", collectThreshold);
        editor.putBoolean("log_clear_enable", logClearEnable);
        editor.putInt("log_clear_interval_value", logClearIntervalValue);
        editor.putInt("log_clear_interval_unit_index", logClearIntervalUnitIndex);

        editor.apply();
    }

    /**
     * 读配置并回填静态字段。
     *
     * <p>日志保留时长做了存量脏配置兜底：数值非正、单位越界都回落到默认的 1 天，
     * 否则 {@code getIntervalInMinutes()} 会算出 0 或负数，清理永远等不到触发。</p>
     */
    public static void loadConfig(Context context) {
        SharedPreferences sp = AppPrefs.get(context);

        autoClearEnable = sp.getBoolean("auto_clear_enable", false);
        autoClearIntervalValue = sp.getInt("auto_clear_interval_value", 1);
        autoClearIntervalUnitIndex = sp.getInt("auto_clear_interval_unit_index", 1);
        // 共建份数：非正或超单笔上限一律回落到出厂默认（5 份 = 500 fLGNS 最低线）
        int fu = sp.getInt("forge_units", DEFAULT_FORGE_UNITS);
        forgeUnits = (fu >= 1 && fu <= MAX_FORGE_UNITS) ? fu : DEFAULT_FORGE_UNITS;
        // 批量转账方式：只认两个已知值，越界（包括旧版本没写过的 key）一律回默认的比例模式
        int tm = sp.getInt("transfer_mode", DEFAULT_TRANSFER_MODE);
        transferMode = (tm == TRANSFER_MODE_RATIO || tm == TRANSFER_MODE_AMOUNT)
                ? tm : DEFAULT_TRANSFER_MODE;
        // 批量充值目标 / 归集阈值：非正数或格式非法都回落到出厂默认，避免整批任务算出 0/负金额
        fundTarget = normalizeTokenAmount(sp.getString("fund_target", DEFAULT_FUND_TARGET), DEFAULT_FUND_TARGET);
        collectThreshold = normalizeTokenAmount(sp.getString("collect_threshold", DEFAULT_COLLECT_THRESHOLD), DEFAULT_COLLECT_THRESHOLD);
        logClearEnable = sp.getBoolean("log_clear_enable", true);
        // 存量脏配置兜底：数值非正、单位越界都回落到默认的 1 天，
        // 否则 getIntervalInMinutes() 会算出 0 或负数，清理永远等不到触发
        int lv = sp.getInt("log_clear_interval_value", 1);
        int lu = sp.getInt("log_clear_interval_unit_index", 2);
        logClearIntervalValue = lv > 0 ? lv : 1;
        logClearIntervalUnitIndex = (lu >= 0 && lu <= 2) ? lu : 2;
    }

    /** 每号共建金额（wei）：份数 × 步进，越界先夹到合法区间再算 */
    public static BigInteger forgeAmountFor(int units) {
        int u = Math.max(1, Math.min(units, MAX_FORGE_UNITS));
        return FORGE_STEP.multiply(BigInteger.valueOf(u));
    }

    /**
     * 校正枚数文案：去尾部空白，非正数或解析失败回落到默认值。
     * 批量充值目标与归集阈值共用这套口径（单位都是 FT 枚数，18 位精度）。
     */
    public static String normalizeTokenAmount(String raw, String fallback) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return fallback;
        try {
            if (new java.math.BigDecimal(s).signum() <= 0) return fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
        return s;
    }

    // endregion
}
