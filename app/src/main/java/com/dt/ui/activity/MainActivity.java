package com.dt.ui.activity;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.annotation.NonNull;

import com.dt.manager.AppGlobal;
import com.dt.manager.AppLogDbHelper;
import com.dt.contract.ArenaContractApi;
import com.dt.contract.ForgeContractApi;
import com.dt.manager.AppPrefs;
import com.dt.model.FuntangConfig;
import com.dt.model.KeyListItem;
import com.dt.batch.BatchEnterTask;
import com.dt.batch.BatchClaimArenaTask;
import com.dt.batch.BatchClaimVestingTask;
import com.dt.ui.adapter.AccountStatsAdapter;
import com.dt.manager.KeyStoreManager;
import com.dt.helper.MainDialogHelper;
import com.dt.helper.MainMenuHelper;
import com.dt.helper.MainDataLoader;
import com.dt.helper.MainStatsBinder;
import com.dt.BuildConfig;
import com.dt.R;
import com.dt.task.TaskLogCallback;
import com.dt.util.Web3AndroidUtil;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.web3j.protocol.Web3j;
import org.web3j.crypto.ECKeyPair;
import org.web3j.protocol.core.DefaultBlockParameterName;

import java.math.BigInteger;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 主界面：私钥、分组与共建统计的总入口，同时是批量入场/批量领取任务的调度中心。
 *
 * <p>三项职责：</p>
 * <ul>
 *   <li>触发三个主屏日常批量任务：批量入场（{@link BatchEnterTask}）、批量领取竞技场奖励
 *       （{@link BatchClaimArenaTask}）、统收释放（{@link BatchClaimVestingTask}），
 *       均确认弹窗 → 验密 → 后台执行，并按运行状态回落按钮可用性
 *       （一次性封顶的批量共建、批量转账、充手续费都在齿轮菜单/子页）；</li>
 *   <li>聚合同步链上共建统计（forgeStatus + FT 余额两波回填），同步期间用进度条与同步栏反馈进度；</li>
 *   <li>作为 {@link TaskLogCallback} 接收各任务日志，按账号归档后追加到页面。</li>
 * </ul>
 *
 * <p>线程约定：任务在后台线程执行，回调可能来自任意线程，所有 UI 写入统一走主线程；
 * 页面销毁后回调仍可能到达，写入前必须先判断 Activity 是否还存活，不能假定调用时机。</p>
 *
 * <p>统计口径以链上同步结果为准，本地只保留上一次快照用于首屏兜底，两者在界面上用同步状态区分。</p>
 */
public class MainActivity extends BaseActivity implements TaskLogCallback {

    /**
     * 元数据实例（构造注入，替代逐处 {@code AppGlobal} 元数据静态穿透）。
     *
     * <p>仅用于纯元数据读写（清单/主号）；会话门控、任务闸门、空闲/日志调度等仍走 {@code AppGlobal}。</p>
     */
    private KeyStoreManager metaManager;

    // region 视图与数据

    /** 当前会话的加解密密码（明文 char[]）：只内存持有，页面销毁时必须清零 */
    public char[] tempUserCryptoKey;
    /**
     * 当前实例的弱引用：私钥管理页改完加解密密码后靠它同步会话密码。
     *
     * <p>用 {@link java.lang.ref.WeakReference} 而不是强引用，避免静态字段把页面
     * 钉在内存里；取出来用前必须判 null，空引用就是“页面已销毁”的信号。</p>
     */
    public static java.lang.ref.WeakReference<MainActivity> sInstance;
    /** 真实账号清单（启用/禁用、含主号），批量任务以它为准 */
    public List<KeyListItem> keyListItemList = new ArrayList<>();
    // 调试专用：地址池展开出的展示行（仅主界面/锦标赛统计用；keyId 为负、无密文，不参与解密和转账）
    private volatile List<KeyListItem> debugKeyItems;

    /** 自动清除定时任务的唯一名字：重建调度时用同一个名字覆盖，避免多份并行 */
    private static final String WORK_AUTO_CLEAR = "work_auto_clear_task";
    /** 自动清除间隔的下限（分钟）：比这更短只会让清理线程频繁起停，没有实际意义 */
    private static final long MIN_ALLOW_MINUTE = 15;
    /** 应用设置存储（轻量开关与待落盘配置） */
    private SharedPreferences spAppSetting;

    // 控件引用：按钮区
    private ImageButton btnSettingGear;
    private TextView btnSecurityWarn;
    /** 标题栏副标题：加载/同步/就绪/失败/运行中，与按钮门控同源 */
    private TextView tvStatusSub;
    private LinearLayout btnBatchEnter, btnBatchClaim;
    private LinearLayout btnBatchVesting;
    /** 主屏批量按钮的运行态视图：运行中要拿「正在跑的那个」当停止键用 */
    private final List<TaskButton> taskButtons = new ArrayList<>(1);
    /**
     * 主屏三个日常批量任务按钮的运行态标记。
     *
     * <p>入场/领取/释放都是一串互不依赖的单号交易，没有「圈」边界，
     * 当前账号跑完就能停，所以 {@code roundBoundary=false}。
     * 一次性封顶的批量共建、批量转账、充手续费都在齿轮菜单/子页，不占本位面的运行态。</p>
     */
    private TaskButton tbEnter;
    private TaskButton tbClaim;
    private TaskButton tbVesting;
    /** 当前正在跑的那个按钮：运行中只有它可点，点一下 = 打完这一圈再停 */
    private volatile TaskButton activeTaskButton;
    /** 本次运行是否已经按过停止：按下后按钮切「停止中」并禁用，避免连点刷日志 */
    private volatile boolean stopRequested = false;
    // 控件引用：日志区
    private TextView tvLog;
    private ScrollView scrollView;
    private LinearLayout layoutLogHeader;
    private TextView tvLogToggle;

    /** 弹窗助手：批量任务确认、密码输入、安全提示 */
    private MainDialogHelper dialogHelper;
    /** 齿轮菜单：各管理页与配置页的入口 */
    private MainMenuHelper menuHelper;
    /** 统计面板绑定器：汇总栏取值与渲染（阶段5 拆出，MainActivity 保留同名转调桩） */
    private MainStatsBinder statsBinder;

    // 控件引用：账号统计列表
    private RecyclerView rvAccountList;
    private AccountStatsAdapter accountStatsAdapter;
    // 汇总栏视图（5 个 TextView + 同步进度条）已移交 MainStatsBinder 持有（见 statsBinder）

    private volatile boolean isTaskRunning = false;
    /**
     * 本页是否真的持有跨页闸门（{@code AppGlobal.acquireTask()} 的返回值）。
     *
     * <p>闸门是 CAS 占锁，会失败：点击时的两层门与 {@code beginTask} 之间仍有极窄的窗口，
     * 详情页单号任务可能在这期间抢先占住。此时任务照跑（密码已验、用户已确认，回滚更糟），
     * 但收尾就<b>不能</b>释放——那把锁是别人的，一放就把详情页任务与其它入口同时放开。
     * 所以单独记一个归属位，保证「谁抢到谁释放」。</p>
     */
    private volatile boolean taskGateOwned = false;
    // 本地账号清单是否已就绪：未就绪时禁止发起批量操作，避免拿半成品清单去跑任务
    private volatile boolean accountDataReady = false;
    // 链上统计状态：主界面上的余额/入场/冠军全是占位 0 时不允许点按钮，
    // 否则用户会据此误判（以为都没充值/都没入场）而重复操作
    private static final int STATS_IDLE = 0;      // 未就绪：等待首轮链上回填
    private static final int STATS_READY = 1;     // 已回填：数据可读
    private static final int STATS_FAILED = 2;    // 首轮失败：保持禁用，汇总栏点按重试
    private volatile int statsPhase = STATS_IDLE;
    // 统计请求序号：onResume/任务结束/本地变更都可能并发触发，只让最新一次结果上屏
    private final java.util.concurrent.atomic.AtomicInteger statsSeq =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 本次 onResume 跳过统计刷新：从子页面返回且数据由子页面回填时用，避免重复拉链 */
    private boolean skipRefreshOnResume = false;
    /** 本次 onResume 只重读本地清单、不拉链上统计：私钥增删改后只需重建行结构 */
    private boolean refreshLocalOnlyOnResume = false;
    /** 本次 onResume 只按最新分组重建展示、不重新拉链上数据：分组名/顺序变更后（地址集合与链上值都没变） */
    private boolean refreshGroupOnlyOnResume = false;
    /** 页面在后台时被判空闲上锁：先压住弹窗，等 onResume 再弹（后台不创建 Dialog） */
    private volatile boolean pendingIdleUnlock = false;

    // endregion

    // region 生命周期

    /**
     * 启动流程：先搭列表与汇总 UI → 置灰按钮 → 自动清理/空闲锁 → 后台初始化密钥管理器
     * → 回到 UI 线程加载本地清单（不触发 RPC）。
     *
     * <p>初始化失败也要把按钮放开（{@code statsPhase} 直接置 READY）：
     * 此时没有可查账号，用户点按钮会得到「无启用密钥」的明确提示，比永远置灰好定位问题。</p>
     */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 先记下 App Context：checkAutoClearBoot() 里的元数据操作跑在独立线程上，
        // 可能早于下面 initKeyManager 那个线程，缺了它只会拿到「应用未初始化」
        AppGlobal.setAppContext(getApplicationContext());
        sInstance = new java.lang.ref.WeakReference<>(this);
        setContentView(R.layout.activity_main);
        metaManager = new KeyStoreManager(this);

        rvAccountList = findViewById(R.id.rv_account_list);

        TextView tvSummaryEnter = findViewById(R.id.tv_summary_enter);
        TextView tvSummaryEnterLabel = findViewById(R.id.tv_summary_enter_label);
        ProgressBar pbStatsSync = findViewById(R.id.pb_stats_sync);
        TextView tvSummaryTodayWin = findViewById(R.id.tv_summary_today_win);
        TextView tvSummaryTotalWin = findViewById(R.id.tv_summary_total_win);
        TextView tvSummaryPrize = findViewById(R.id.tv_summary_prize);
        statsBinder = new MainStatsBinder(this, tvSummaryEnterLabel, tvSummaryEnter,
                tvSummaryTodayWin, tvSummaryTotalWin, tvSummaryPrize, pbStatsSync);

        rvAccountList.setLayoutManager(new LinearLayoutManager(this));
        accountStatsAdapter = new AccountStatsAdapter();
        rvAccountList.setAdapter(accountStatsAdapter);
        // 共建行没有详情页可去（对局未开放）：不挂行点击监听，整行不可点（适配器已兼容 null）

        spAppSetting = AppPrefs.get(this);

        dialogHelper = new MainDialogHelper(this);
        menuHelper = new MainMenuHelper(this, spAppSetting);

        bindViews();
        setupButtonEvents();
        // 本地清单尚未加载：先把操作按钮置灰，加载完成（或加载失败）后再放开
        applyButtonEnabledState();
        setupGearMenu();
        checkAutoClearBoot();
        setupIdleLockCallback();

        // 注册 AppGlobal 的日志回调
        AppGlobal.setLogCallback(this);
        // 自动过程提示（定时清理等）只上屏、不落库
        AppGlobal.setUiLogCallback((keyNo, type, msg) -> appendUiLog(keyNo, msg));

        com.dt.util.AppExecutors.get().networkIO().execute(() -> {
            try {
                AppGlobal.initKeyManager(getApplicationContext());
                runOnUiThread(() -> {
                    // 初始化成功不再上屏：本地私钥加载属于后台准备，成功时对用户无实际意义
                    // 初始化只加载本地私钥列表，不触发 RPC
                    loadKeyListLocalOnly(this::applyLocalDefaults);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    appendUiLog(null, "错误：密钥管理器初始化失败:" + e.getMessage());
                    // 初始化失败也要放开按钮：此时没有可查账号，交给点击时的“无启用密钥”提示
                    statsPhase = STATS_READY;
                    accountDataReady = true;
                    applyButtonEnabledState();
                });
            }
        });
    }

    // endregion

    // region 视图与事件绑定

    /** 集中取控件引用：只做 findViewById，不涉及状态与监听 */
    private void bindViews() {
        btnSettingGear = findViewById(R.id.btn_setting_gear);
        btnSecurityWarn = findViewById(R.id.btn_security_warn);
        // 标题后拼版本号：取自 build.gradle 的 versionName，发版改号时这里自动跟随，不用改文案
        TextView tvAppTitle = findViewById(R.id.tv_app_title);
        tvAppTitle.setText(getString(R.string.app_name) + " v" + BuildConfig.VERSION_NAME);
        tvStatusSub = findViewById(R.id.tv_status_sub);
        btnBatchEnter = findViewById(R.id.btn_batch_enter);
        btnBatchClaim = findViewById(R.id.btn_batch_claim);
        btnBatchVesting = findViewById(R.id.btn_batch_vesting);
        bindTaskButtons();
        tvLog = findViewById(R.id.tv_log);
        scrollView = findViewById(R.id.scrollView);
        layoutLogHeader = findViewById(R.id.layout_log_header);
        tvLogToggle = findViewById(R.id.tv_log_toggle);
    }

    /**
     * 把批量入场与批量领取按钮包装成运行态视图：记下文字控件、原始文案与原始配色。
     *
     * <p>运行中需要把它临时换成「停止」键，跑完必须原样还原。原始配色直接取自
     * {@code getBackgroundTintList()}（即 layout 里的 {@code backgroundTint}），
     * 不在代码里再写一份色表——以后调按钮配色只改 XML 就够。</p>
     *
     * <p>{@code roundBoundary=false}：入场/领取都是一串独立单号交易（每号 previewJoin→approve→joinGame
     * 或逐号 claim），没有「圈」边界，当前账号跑完就能停。</p>
     */
    private void bindTaskButtons() {
        taskButtons.clear();
        tbEnter = new TaskButton(btnBatchEnter, findViewById(R.id.tv_btn_enter_label),
                R.string.common_btn_batch_arena, btnBatchEnter.getBackgroundTintList(), false);
        taskButtons.add(tbEnter);
        tbClaim = new TaskButton(btnBatchClaim, findViewById(R.id.tv_btn_claim_label),
                R.string.common_btn_batch_claim, btnBatchClaim.getBackgroundTintList(), false);
        taskButtons.add(tbClaim);
        tbVesting = new TaskButton(btnBatchVesting, findViewById(R.id.tv_btn_vesting_label),
                R.string.common_btn_batch_vesting, btnBatchVesting.getBackgroundTintList(), false);
        taskButtons.add(tbVesting);
    }

    /**
     * 绑定三个批量按钮与日志区折叠。
     *
     * <p>日志区默认展开（scrollView 可见），点标题行切换；
     * 汇总栏在统计失败时兼作重试入口，其它状态下点按不产生副作用。</p>
     */
    private void setupButtonEvents() {
        btnSecurityWarn.setOnClickListener(v -> dialogHelper.showSecurityWarningDialog());

        layoutLogHeader.setOnClickListener(v -> {
            boolean visible = scrollView.getVisibility() == View.VISIBLE;
            scrollView.setVisibility(visible ? View.GONE : View.VISIBLE);
            tvLogToggle.setText(visible
                    ? getString(R.string.arrow_collapsed)
                    : getString(R.string.arrow_expanded));
        });
        scrollView.setVisibility(View.VISIBLE);

        // 入场/领取都是占运行态的任务按钮：空闲开活；运行中点它 = 当前账号跑完就停
        btnBatchEnter.setOnClickListener(v -> onTaskButtonClick(this::handleBatchEnterClick));
        btnBatchClaim.setOnClickListener(v -> onTaskButtonClick(this::handleBatchClaimArenaClick));
        btnBatchVesting.setOnClickListener(v -> onTaskButtonClick(this::handleBatchVestingClick));

        // 统计加载失败时，汇总栏兼作重试入口（其他状态下点按无副作用）
        statsBinder.setEnterClickListener(v -> {
            if (statsPhase == STATS_FAILED) loadStatsOverview();
        });

        // 副标题双用途：① 会话过期后就地弹密码框解锁；② 任务运行中兼作停止入口——
        // 领取任务运行时它的主屏停止键可点（activeTaskButton == tbClaim），但菜单/详情页等
        // 无按钮入口的任务期间这里是它们唯一的停止出口，保留 activeTaskButton == null 分支。
        tvStatusSub.setOnClickListener(v -> {
            if (isTaskRunning && activeTaskButton == null) {
                requestStop();
                return;
            }
            if (!accountDataReady || isTaskRunning || keyListItemList.isEmpty()) return;
            if (!AppGlobal.isSessionLocked()) return;
            showIdleUnlockDialog();
        });
    }

    // endregion

    // region 批量入场入口

    /**
     * 批量竞技场入场：互斥 → 就绪 → 启用账号 → 确认弹窗 → 验密 → 后台执行三段式任务。
     *
     * <p>入场费/体力/排队规则由任务内逐号 previewJoin 预检把关，弹窗只做整体口径
     * 说明与二次确认；密码数组用完必须 {@code Arrays.fill} 清零，无论成败 finally 都要
     * {@code endTask} 放锁。</p>
     */
    private void handleBatchEnterClick() {
        // 两层门「本地先判、全局后判」：先看本页 isTaskRunning（快，且能提示“本页正在跑”），
        // 再靠短路求值判跨页闸门（子页任务可能还在跑，本页看不到它，不判就会并发签名）
        if (isTaskRunning || AppGlobal.isTaskBusy()) {
            android.widget.Toast.makeText(this, R.string.task_running, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureAccountDataReady()) return;
        List<KeyListItem> enabledList = getEnabledKeyItems();
        if (enabledList.isEmpty()) {
            android.widget.Toast.makeText(this, R.string.no_enabled_key, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        Log.d("UI_CLICK", "点击【批量入场】按钮");
        // 确认弹窗 → 验密：任一取消都不锁按钮，密码通过才进入任务锁定
        dialogHelper.showEnterDialog(() -> dialogHelper.showDecryptPasswordDialog(pwdCharArray -> {
            beginTask(tbEnter);
            com.dt.util.AppExecutors.get().networkIO().execute(() -> {
                try {
                    BatchEnterTask.batchEnterAllResume(getApplicationContext(), this,
                            enabledList, pwdCharArray);
                } catch (Exception e) {
                    runOnUiThread(() -> appendLog("", "ARENA", "错误：批量入场外层异常：" + e.getMessage()));
                    Log.e("BATCH_ENTER", "异常", e);
                } finally {
                    Arrays.fill(pwdCharArray, (char) 0);
                    runOnUiThread(this::endTask);
                }
            });
        }));
    }

    // endregion

    // region 批量任务入口

    /**
     * 统收释放（批量领取共建释放，主屏按钮入口）：互斥 → 就绪 → 启用账号 → 确认弹窗 → 验密 → 后台执行。
     *
     * <p>与批量领取同构（{@code tbVesting} 为停止键），跑 {@link BatchClaimVestingTask} 把
     * Vesting 合约里的共建释放逐号领回各号钱包（FT）。</p>
     */
    private void handleBatchVestingClick() {
        if (isTaskRunning || AppGlobal.isTaskBusy()) {
            android.widget.Toast.makeText(this, R.string.task_running, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureAccountDataReady()) return;
        List<KeyListItem> enabledList = getEnabledKeyItems();
        if (enabledList.isEmpty()) {
            android.widget.Toast.makeText(this, R.string.no_enabled_key, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        Log.d("UI_CLICK", "点击【统收释放】按钮");
        dialogHelper.showClaimVestingDialog(() -> dialogHelper.showDecryptPasswordDialog(pwdCharArray -> {
            beginTask(tbVesting);
            com.dt.util.AppExecutors.get().networkIO().execute(() -> {
                try {
                    BatchClaimVestingTask.batchClaimAllResume(getApplicationContext(), this,
                            enabledList, pwdCharArray);
                } catch (Exception e) {
                    runOnUiThread(() -> appendLog("", "VESTING", "错误：统收释放外层异常：" + e.getMessage()));
                    Log.e("BATCH_CLAIM_VESTING", "异常", e);
                } finally {
                    Arrays.fill(pwdCharArray, (char) 0);
                    runOnUiThread(this::endTask);
                }
            });
        }));
    }

    /**
     * 批量领取竞技场奖励（主屏按钮入口）：互斥 → 就绪 → 启用账号 → 确认弹窗 → 验密 → 后台执行。
     *
     * <p>与批量入场同构：领奖逐号很快但有主屏停止键（{@code tbClaim}），运行中点按钮即请求停止；
     * 密码数组用完必须 {@code Arrays.fill} 清零，无论成败 finally 都要 {@code endTask} 放锁。</p>
     */
    public void handleBatchClaimArenaClick() {
        // 两层门「本地先判、全局后判」：先看本页 isTaskRunning（快，且能提示“本页正在跑”），
        // 再靠短路求值判跨页闸门（子页任务可能还在跑，本页看不到它，不判就会并发签名）
        if (isTaskRunning || AppGlobal.isTaskBusy()) {
            android.widget.Toast.makeText(this, R.string.task_running, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureAccountDataReady()) return;
        List<KeyListItem> enabledList = getEnabledKeyItems();
        if (enabledList.isEmpty()) {
            android.widget.Toast.makeText(this, R.string.no_enabled_key, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        Log.d("UI_CLICK", "点击【批量领取】按钮");
        // 确认弹窗 → 验密：任一取消都不锁按钮，密码通过才进入任务锁定
        dialogHelper.showClaimArenaDialog(() -> dialogHelper.showDecryptPasswordDialog(pwdCharArray -> {
            beginTask(tbClaim);
            com.dt.util.AppExecutors.get().networkIO().execute(() -> {
                try {
                    BatchClaimArenaTask.batchClaimAllResume(getApplicationContext(), this,
                            enabledList, pwdCharArray);
                } catch (Exception e) {
                    runOnUiThread(() -> appendLog("", "CLAIM", "错误：批量领取竞技场奖励外层异常：" + e.getMessage()));
                    Log.e("BATCH_CLAIM_ARENA", "异常", e);
                } finally {
                    Arrays.fill(pwdCharArray, (char) 0);
                    runOnUiThread(this::endTask);
                }
            });
        }));
    }

    /** 任务开始/结束时统一改按钮可用性；真正的判定条件在 {@link #applyButtonEnabledState()} */
    private void setTaskButtonsEnabled(boolean enabled) {
        isTaskRunning = !enabled;
        applyButtonEnabledState();
    }

    /**
     * 任务开始：锁住主屏按钮，只把「正在跑的那个」留成停止键。
     *
     * <p>先清两个请求标记：上一次的停止/取消标记若被带进来，任务一启动就会自行退出。</p>
     *
     * <p>齿轮菜单同时收起来：任务开始时还开着的菜单必须关掉，否则里面那些写操作项
     * 会停在「任务启动前」的可用态上（置灰是在菜单弹出时算的）。</p>
     */
    private void beginTask(TaskButton active) {
        // 占用跨页闸门：与详情页单号任务互斥（点击时已判过，这里兜住并发窗口）。
        // 必须记住是否抢到：收尾只释放自己抢到的锁
        taskGateOwned = AppGlobal.acquireTask();
        if (!taskGateOwned) {
            appendUiLog(null, "⚠ 跨页闸门正被另一入口占用，本次任务未取得互斥，收尾不会释放该锁");
        }
        activeTaskButton = active;
        stopRequested = false;
        Web3AndroidUtil.resetStop();
        Web3AndroidUtil.resetCancel();
        menuHelper.dismissPopup();
        setTaskButtonsEnabled(false);
    }

    /**
     * 任务收尾：清掉停止态，按钮回各自的文案与配色。
     *
     * <p>两个标记都要清：{@code beginTask} 里也会清，但它只在「开新任务」时执行；
     * 上一次「立即取消」的标记若残留，下一次任务（无论走哪个入口）会一开头就自行退出。
     * 收尾时线程已经结束，清掉不会漏响应。</p>
     */
    private void endTask() {
        activeTaskButton = null;
        stopRequested = false;
        Web3AndroidUtil.resetStop();
        Web3AndroidUtil.resetCancel();
        setTaskButtonsEnabled(true);
        // 任务收尾必须放闸门，否则详情页之后所有操作都会被拒绝；只放自己抢到的那把（见 taskGateOwned）
        if (taskGateOwned) {
            taskGateOwned = false;
            AppGlobal.releaseTask();
        }
    }

    /**
     * 密码框显示期间，主界面一律不吃触摸。
     *
     * <p>弹窗自己的手势走的是它自己的窗口，根本不会经过这里；能走到这里的只有“穿透”下来的那一批：
     * 弹窗窗口首帧还没注册好触摸区域时，系统会把第二击又派发回底下的 Activity
     * （logcat 里因此能连出两条「点击【xx】按钮」，并建出第二个 EditText）。
     * 在这一层直接吞掉，比去每个点击入口重复判一遍更彻底：主屏各批量按钮、齿轮菜单、汇总栏、安全提醒一并覆盖。</p>
     *
     * <p>看的是“有没有任何模态弹窗在显示”（{@code isModalDialogShowing}），不是只看密码框：
     * 安全提醒、日志这类弹窗同样存在首帧未就绪的空档。</p>
     *
     * <p>整串吞是安全的：对应的 DOWN 已经吞掉了，后续 MOVE/UP 到达时也没有控件能把它拼成一次点击。</p>
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (dialogHelper != null && dialogHelper.isModalDialogShowing()) return true;
        return super.dispatchTouchEvent(ev);
    }

    /**
     * 批量任务按钮的唯一入口：空闲时开任务，运行中则转成「停止」请求。
     *
     * <p>运行中各按钮里只有正在跑的那个还是 {@code enabled}（见
     * {@link #applyButtonEnabledState()}），所以「停止」分支实际只会被它触发。</p>
     *
     * <p>第三道门是弹窗：弹窗刚弹出来的头一两百毫秒里，它的窗口首帧还没走完 layout，
     * 那一段里点在底下的第二击会直接落到这里（logcat 里能连续看到两条「点击【xx】按钮」）。
     * 不挡就会重建一个密码框，所以有弹窗盖着时把这一击直接丢掉——用户想接着用，
     * 就把已经弹出来的那个填完，不用重新点按钮。</p>
     */
    private void onTaskButtonClick(Runnable startTask) {
        if (isTaskRunning) {
            requestStop();
            return;
        }
        if (dialogHelper.isModalDialogShowing()) return;
        startTask.run();
    }

    /**
     * 「就停在这里」：共建是一串互不依赖的账号交易（每号 quote→approve→forge），
     * 没有押金/半轮锁仓风险，走立即取消：当前账号处理完就跳出，已上链的交易不回滚。
     *
     * <p>菜单入口任务（批量领取竞技场奖励）没有主屏停止键（{@code activeTaskButton == null}），
     * 由副标题点击触发本方法；主屏按钮任务仍走各自按钮。</p>
     *
     * <p>{@code roundBoundary} 分支保留：以后若接入有「批次边界」语义的任务，
     * 换 {@link Web3AndroidUtil#requestStopAfterRound()} 即可，停法差异只在提示文案。</p>
     */
    private void requestStop() {
        if (!isTaskRunning || stopRequested) return;
        if (activeTaskButton == null) {
            // 副标题兼作停止入口的领取任务：无按钮可置灰，刷新副标题给「已请求停止」反馈
            stopRequested = true;
            Web3AndroidUtil.requestCancel();
            appendUiLog(null, "⏸ 已请求停止：当前账号处理完就停，已上链的交易不回滚");
            refreshStatusSubtitle();
            return;
        }
        stopRequested = true;
        if (activeTaskButton.roundBoundary) {
            Web3AndroidUtil.requestStopAfterRound();
            appendUiLog(null, "⏸ 已请求停止：当前这批跑完就停");
        } else {
            Web3AndroidUtil.requestCancel();
            appendUiLog(null, "⏸ 已请求停止：当前账号处理完就停，已上链的交易不回滚");
        }
        applyButtonEnabledState();
    }

    /**
     * 按钮可用 = 本地清单已就绪 && 首轮链上统计已回填 && 当前没有任务在跑。
     * 关键在第二项：统计没回来之前，界面上的余额/入场/冠军全是占位 0，
     * 与真实的 0 无法区分，此时放行等于让用户基于错数据去点批量充值/入场。
     *
     * <p>运行中是唯一例外：正在跑的那个按钮要保持可点（红底「停止」），
     * 它是用户在长任务里唯一的出口；已经按过停止就一并置灰，避免连点。</p>
     *
     * <p>齿轮不在这里管：任务跑着时齿轮仍然可点，但菜单里的写操作项由
     * {@code MainMenuHelper} 逐项置灰，只留「看日志」「锦标赛统计」两个只读入口 ——
     * 连打十来圈的途中查日志是刚需，不该逼用户先停任务。</p>
     */
    private void applyButtonEnabledState() {
        runOnUiThread(() -> {
            boolean ready = accountDataReady && statsPhase == STATS_READY;
            boolean idle = ready && !isTaskRunning;
            for (TaskButton b : taskButtons) {
                boolean stopKey = isTaskRunning && b == activeTaskButton;
                boolean clickable = idle || (stopKey && !stopRequested);
                b.layout.setEnabled(clickable);
                b.layout.setAlpha(clickable ? 1.0f : 0.5f);
                if (stopKey) {
                    b.label.setText(stopRequested
                            ? R.string.common_btn_stopping : R.string.common_btn_stop_after_round);
                    b.layout.setBackgroundTintList(
                            android.content.res.ColorStateList.valueOf(getColor(R.color.btn_stop)));
                } else {
                    b.label.setText(b.labelRes);
                    b.layout.setBackgroundTintList(b.tint);
                }
            }
            refreshStatusSubtitle();
        });
    }

    /**
     * 批量按钮的运行态视图：布局、文字控件、原始文案资源、原始背景色，
     * 以及「这个按钮背后的任务有没有圈边界」。
     */
    private static final class TaskButton {
        final LinearLayout layout;
        final TextView label;
        final int labelRes;
        final android.content.res.ColorStateList tint;
        /** true = 任务按圈跑，必须停在圈边界；false = 可直接取消 */
        final boolean roundBoundary;

        TaskButton(LinearLayout layout, TextView label, int labelRes,
                   android.content.res.ColorStateList tint, boolean roundBoundary) {
            this.layout = layout;
            this.label = label;
            this.labelRes = labelRes;
            this.tint = tint;
            this.roundBoundary = roundBoundary;
        }
    }

    /**
     * 刷新标题栏副标题。
     *
     * <p>六种状态与按钮门控同源（{@code accountDataReady} / {@code statsPhase} /
     * {@code isTaskRunning} / 会话是否锁定），所以主要在 {@link #applyButtonEnabledState()}
     * 里调用：任何一个状态变化都会走到那里，标题栏文案因此不会和「按钮能不能点」打架。</p>
     *
     * <p>判定顺序有讲究——任务运行中优先于统计态：任务跑起来时按钮被锁，
     * 此时提示「运行中」比提示「已就绪」更贴近用户看到的现象。会话锁定排在「无账号」之后：
     * 列表为空时本来就没有可解密的东西，提示解锁只会误导。</p>
     *
     * <p>「已锁定」这一支同时换琥珀色：这是唯一需要用户就地动手的状态，
     * 光靠一段小字很容易被当成普通提示略过。</p>
     */
    private void refreshStatusSubtitle() {
        if (tvStatusSub == null) return;
        // 有账号、没跑任务、会话为空 → 需要用户输密码；三者缺一都不该提示解锁
        boolean locked = !isTaskRunning && !keyListItemList.isEmpty() && AppGlobal.isSessionLocked();
        String text;
        if (!accountDataReady) {
            text = getString(R.string.main_status_loading);
        } else if (isTaskRunning) {
            if (activeTaskButton == null) {
                // 菜单入口任务（领取）：副标题兼作停止键，文案明确可点、停止请求后同步反馈
                text = getString(stopRequested ? R.string.main_status_claim_stopping
                        : R.string.main_status_claim_running);
            } else {
                text = getString(R.string.main_status_running);
            }
        } else if (keyListItemList.isEmpty()) {
            text = getString(R.string.main_status_empty);
        } else if (locked) {
            text = getString(R.string.main_status_locked);
        } else if (statsPhase == STATS_FAILED) {
            text = getString(R.string.main_status_failed);
        } else if (statsPhase == STATS_IDLE) {
            text = getString(R.string.main_status_syncing);
        } else {
            text = getString(R.string.main_status_ready,
                    getEnabledKeyItems().size(), keyListItemList.size());
        }
        tvStatusSub.setText(text);
        tvStatusSub.setTextColor(getColor(locked ? R.color.status_locked : R.color.status_normal));
    }

    // 清单/统计未就绪时点击（按钮已置灰，此处兼顾无障碍/代码路径）：明确提示，不拿半成品数据跑任务
    private boolean ensureAccountDataReady() {
        if (!accountDataReady) {
            android.widget.Toast.makeText(this, R.string.account_loading_hint,
                    android.widget.Toast.LENGTH_SHORT).show();
            return false;
        }
        if (statsPhase == STATS_FAILED) {
            android.widget.Toast.makeText(this, R.string.stats_load_failed_hint,
                    android.widget.Toast.LENGTH_SHORT).show();
            return false;
        }
        if (statsPhase != STATS_READY) {
            android.widget.Toast.makeText(this, R.string.account_loading_hint,
                    android.widget.Toast.LENGTH_SHORT).show();
            return false;
        }
        return true;
    }

    // endregion

    // region 溢出菜单（⋮）与自动清理

    /** 溢出菜单（⋮）：点开右上角折叠菜单（设置、统计、各种管理页的入口都在这） */
    private void setupGearMenu() {
        btnSettingGear.setOnClickListener(v -> menuHelper.showCollapseMenu(v));
    }

    /**
     * 启动时的自动清理检查：私钥清除与日志清除各管各的开关与时间戳。
     *
     * <p>机制是「懒执行」：没有常驻定时器，靠启动时比对上次执行时间戳来判断是否到期，
     * 所以 App 没打开期间不会清，下次打开时补齐一次。</p>
     *
     * <p>日志清除只删早于保留时长的旧记录（不是清空），且删到 0 条时不写日志，
     * 避免每次启动都往日志区刷一行无用记录。</p>
     */
    private void checkAutoClearBoot() {
        FuntangConfig.loadConfig(this);
        SharedPreferences spTs = AppPrefs.get(this);
        long now = System.currentTimeMillis();

        // 检查私钥自动清除
        if (FuntangConfig.autoClearEnable) {
            long lastClearTs = spTs.getLong("last_clear_timestamp", 0);
            long clearIntervalMs = getClearIntervalMs(FuntangConfig.autoClearIntervalValue, FuntangConfig.autoClearIntervalUnitIndex);

            if (now - lastClearTs >= clearIntervalMs) {
                com.dt.util.AppExecutors.get().networkIO().execute(() -> {
                    try {
                        // 清空私钥是纯数据库操作，不需要密码；走会话门的话，
                        // 冷启动时 initKeyManager 还在另一个线程里跑，这里必然抛异常，自动清除等于失效
                        KeyStoreManager mgr = metaManager;
                        mgr.clearAllKeys();
                        spTs.edit().putLong("last_clear_timestamp", now).apply();
                        runOnUiThread(() -> appendUiLog(null, "警告：检测到自动清除计时到期，打开 APP 自动清空全部私钥！"));
                    } catch (Exception ignored) {
                    }
                });
            }
        }

        // 检查日志自动清理（独立开关：只删除早于保留时长的旧记录）
        if (FuntangConfig.logClearEnable) {
            long lastLogClearTs = spTs.getLong("last_log_clear_timestamp", 0);
            long logClearIntervalMs = getClearIntervalMs(FuntangConfig.logClearIntervalValue, FuntangConfig.logClearIntervalUnitIndex);

            if (now - lastLogClearTs >= logClearIntervalMs) {
                com.dt.util.AppExecutors.get().networkIO().execute(() -> {
                    try {
                        long cutoff = now - logClearIntervalMs;
                        AppLogDbHelper dbHelper = AppLogDbHelper.getInstance(this);
                        int deletedCount = dbHelper.deleteLogsOlderThan(cutoff)
                                + dbHelper.deleteDailyStatusOlderThan(cutoff)
                                + dbHelper.deleteFailureLogsOlderThan(cutoff);
                        spTs.edit().putLong("last_log_clear_timestamp", now).apply();
                        // 没删到东西就不刷屏：启动即校验，每次都写一行会把日志区冲满
                        if (deletedCount > 0) {
                            runOnUiThread(() -> appendUiLog(null, "日志清理到期，已清理 " + deletedCount + " 条旧记录"));
                        }
                    } catch (Exception ignored) {
                    }
                });
            }

            // 启动定时清理日志调度器（App 运行期间按间隔删除旧记录）
            long logClearMinutes = AppGlobal.getIntervalInMinutes(
                    FuntangConfig.logClearIntervalValue, FuntangConfig.logClearIntervalUnitIndex);
            AppGlobal.startLogClearScheduler(logClearMinutes);
        } else {
            // 开关关闭：停掉运行中的日志清理线程
            AppGlobal.stopLogClearScheduler();
        }
    }

    /** 单位索引转毫秒（0 分钟 / 1 小时 / 2 天）；索引异常时按小时处理 */
    private long getClearIntervalMs(int value, int unitIndex) {
        switch (unitIndex) {
            case 0:
                return java.util.concurrent.TimeUnit.MINUTES.toMillis(value);
            case 1:
                return java.util.concurrent.TimeUnit.HOURS.toMillis(value);
            case 2:
                return java.util.concurrent.TimeUnit.DAYS.toMillis(value);
            default:
                return java.util.concurrent.TimeUnit.HOURS.toMillis(value);
        }
    }

    /**
     * 会话空闲超时回调：提示并弹解密弹窗重新解锁。
     *
     * <p>三处刻意的写法：</p>
     * <ul>
     *   <li>{@code onIdleLock} 是 {@link AppGlobal} 上的静态字段，直接捕获 this 会让页面被静态引用钉在内存里；
     *   这里只持有弱引用，页面已回收就静默丢弃；</li>
     *   <li>回调触发时页面很可能在后台（App 挂着但人不在），此时不立刻 show：
     *   在不可见的窗口上创建 Dialog 既白做也容易撞 {@code BadTokenException}，
     *   所以先记 pending，等 onResume 再弹；</li>
     *   <li>弹之前再判一次 isFinishing/isDestroyed，兜住「回调到达时页面正好在销毁」。</li>
     * </ul>
     */
    private void setupIdleLockCallback() {
        final java.lang.ref.WeakReference<MainActivity> ref = new java.lang.ref.WeakReference<>(this);
        AppGlobal.setOnIdleLock(() -> {
            MainActivity act = ref.get();
            if (act != null) act.onIdleLocked();
        });
    }

    /** 空闲上锁回调的落地：不保证在主线程，也不保证页面在前台 */
    private void onIdleLocked() {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            appendUiLog(null, "会话已过期 · 点顶部状态或任一操作按钮输入密码即可，不用重启");
            // 副标题立刻切成琥珀色「已锁定」：这是用户能看见的就地解锁入口
            refreshStatusSubtitle();
            if (!isForeground()) {
                // 人不在屏幕前：只记标记，回前台再弹，避免在后台创建 Dialog
                pendingIdleUnlock = true;
                return;
            }
            showIdleUnlockDialog();
        });
    }

    /** 弹解密框恢复会话：密码通过后重建密钥管理器、刷新清单并重算按钮门控 */
    private void showIdleUnlockDialog() {
        pendingIdleUnlock = false;
        if (isFinishing() || isDestroyed()) return;
        dialogHelper.showDecryptPasswordDialog(pwdCharArray -> com.dt.util.AppExecutors.get().networkIO().execute(() -> {
            try {
                AppGlobal.initKeyManager(getApplicationContext());
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    appendUiLog(null, "密码验证成功，会话已恢复");
                    refreshCipherKeyList();
                    // 副标题与按钮门控同源，会话变化后重算一次
                    applyButtonEnabledState();
                });
            } catch (Exception e) {
                runOnUiThread(() -> appendLog("", "", "错误：密码验证失败：" + e.getMessage()));
            } finally {
                Arrays.fill(pwdCharArray, (char) 0);
            }
        }));
    }

    // endregion

    // region 对外数据接口

    /** 取本地清单中已启用的账号（批量任务的输入） */
    public List<KeyListItem> getEnabledKeyItems() {
        List<KeyListItem> enabled = new ArrayList<>();
        for (KeyListItem item : keyListItemList) {
            if (item.enabled) enabled.add(item);
        }
        return enabled;
    }

    /** 取勾选中的账号；调试模式固定地址池优先，保证统计与界面地址一致 */
    public List<KeyListItem> getSelectedKeyItem() {
        // 调试模式：锦标赛统计按地址池展示行出数，与主界面看到的地址一致
        List<KeyListItem> debug = debugKeyItems;
        if (FuntangConfig.DEBUG_FIXED_ADDR_ENABLE && debug != null && !debug.isEmpty()) {
            return new ArrayList<>(debug);
        }
        List<KeyListItem> res = new ArrayList<>();
        for (KeyListItem item : keyListItemList) {
            if (item.isChecked) res.add(item);
        }
        return res;
    }

    /** 读分组名列表（逗号串存储，空项忽略）；与分组表数据库是两份数据，供旧逻辑兼容 */
    public List<String> loadGroupList() {
        String raw = spAppSetting.getString("group_list", "");
        List<String> list = new ArrayList<>();
        if (!raw.isEmpty()) {
            for (String s : raw.split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) list.add(t);
            }
        }
        return list;
    }

    /** 写分组名列表：拼成逗号串存入本地 SP */
    public void saveGroupList(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(list.get(i));
        }
        spAppSetting.edit().putString("group_list", sb.toString()).apply();
    }

    /** 刷新私钥清单（含地址等耗时工作），具体逻辑在 MainDataLoader */
    public void refreshCipherKeyList() {
        MainDataLoader.refreshCipherKeyList(this, this, keyListItemList);
    }

    // endregion

    // region 日志与运行状态

    /**
     * 任务日志回调：先上屏，再在子线程落库。
     *
     * <p>只有用户主动触发的操作（批量任务、密钥增删等）才走这里；
     * 启动初始化、定时清理这类后台过程日志走 {@link #appendUiLog}，不写库，
     * 否则数据库会被过程日志迅速撞满。</p>
     *
     * @param keyNo 密钥编号，空串/空白视为无归属
     * @param type  日志类型，空串/空白视为无类型
     */
    @Override
    public void onLog(final String keyNo, final String type, final String msg) {
        String safeKeyNo = (keyNo == null || keyNo.trim().isEmpty()) ? null : keyNo.trim();
        String safeType = (type == null || type.trim().isEmpty()) ? null : type.trim();
        final long timeMs = System.currentTimeMillis();
        appendLogToUi(safeKeyNo, msg, timeMs);
        // 只有用户主动触发的操作（批量任务、密钥增删等）才落库
        com.dt.util.AppExecutors.get().networkIO().execute(() -> AppLogDbHelper.getInstance(this).insertLog(safeKeyNo, safeType, msg, timeMs));
    }

    /**
     * 只上屏不落库的日志：用于启动初始化、定时清理、自动刷新这类非用户点击触发的过程信息。
     *
     * @param keyNo 密钥编号，空串/空白视为无归属
     */
    public void appendUiLog(String keyNo, String msg) {
        String safeKeyNo = (keyNo == null || keyNo.trim().isEmpty()) ? null : keyNo.trim();
        appendLogToUi(safeKeyNo, msg, System.currentTimeMillis());
    }

    private void appendLogToUi(final String safeKeyNo, final String msg, final long timeMs) {
        runOnUiThread(() -> {
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy‑MM‑dd HH:mm:ss", Locale.getDefault());
            StringBuilder sb = new StringBuilder();
            sb.append("[").append(sdf.format(new Date(timeMs))).append("]");
            if (safeKeyNo != null) sb.append("[").append(safeKeyNo).append("]");
            sb.append(msg);
            tvLog.setText(tvLog.getText() + sb.toString() + "\n");
            scrollView.post(() -> scrollView.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    /**
     * 写一条带类型、会落库的运行日志（等价于 {@link #onLog}）。
     *
     * <p>保留这个别名是因为任务层统一用 {@code appendLog} 这个叫法，两边不要各写一套。</p>
     */
    public void appendLog(String keyNo, String type, String msg) {
        onLog(keyNo, type, msg);
    }

    /** 密码输入回调：pwd 为明文 char[]，回调方用完后必须自行清零 */
    public interface PasswordCallback {
        /** @param pwd 用户输入的明文密码，调用方负责 Arrays.fill 清零 */
        void onInputPwd(char[] pwd);
    }

    /** 本地清单构好后的回调：items 为后台线程提前拼好的展示行（链上数值此时全是占位） */
    public interface StatsReadyCallback {
        /** @param items 可直接丢给适配器渲染的列表，已含分组头 */
        void onReady(List<AccountStatsAdapter.DisplayItem> items);
    }

    /** 弹窗助手：批量任务、密码输入、安全提示都由它统一弹出 */
    public MainDialogHelper getDialogHelper() {
        return dialogHelper;
    }

    /**
     * 是否有批量任务正在跑：任务层靠它拦住重复启动，齿轮菜单也靠它决定
     * 要不要把写操作项置灰（见 {@code MainMenuHelper#applyTaskRunningLock}）。
     */
    public boolean isRunning() {
        return isTaskRunning;
    }

    /**
     * 标记任务开始/结束：只切按钮可用性（{@code setTaskButtonsEnabled}），
     * 真正的运行标记由任务层自己维护，避免两边状态不同步。
     */
    public void setRunning(boolean running) {
        setTaskButtonsEnabled(!running);
    }

    // endregion

    // region 页面回调与结果回填

    /** 退出时收起菜单、关掉残留弹窗并清空会话密码，同时注销单例引用与静态回调 */
    @Override
    protected void onDestroy() {
        super.onDestroy();
        menuHelper.dismissPopup();
        // 弹窗不主动 dismiss 会留下 WindowLeaked 警告，且销毁后状态不好回收
        if (dialogHelper != null) dialogHelper.dismissModalDialogs();
        if (tempUserCryptoKey != null) {
            Arrays.fill(tempUserCryptoKey, (char) 0);
            tempUserCryptoKey = null;
        }
        // 静态回调不能留着指向本页面：页面销毁后空闲线程仍会调，轻则泄漏、重则撞 BadTokenException
        AppGlobal.setOnIdleLock(null);
        pendingIdleUnlock = false;
        if (sInstance != null && sInstance.get() == this) sInstance = null;
    }

    /**
     * 回到前台：每次都跑一次自动清理检查，再按「本次从哪个页返回」决定刷新的粒度——
     * 系统设置页返回跳过刷新，私钥类页面返回只重读本地（不拉链），其余情况不刷新。
     */
    @Override
    protected void onResume() {
        super.onResume();
        checkAutoClearBoot();

        if (skipRefreshOnResume) {
            skipRefreshOnResume = false;
            Log.d("MainActivity", "onResume: skip refresh from sys config");
        } else if (refreshLocalOnlyOnResume) {
            refreshLocalOnlyOnResume = false;
            loadKeyListLocalOnly(this::applyLocalDefaults);
            Log.d("MainActivity", "onResume: refresh local only from key manage");
        } else if (refreshGroupOnlyOnResume) {
            refreshGroupOnlyOnResume = false;
            // 分组/编号等本地变更只改标签，沿用已有链上值不再发 RPC；
            // 但首屏链上数据还没回来（STATS_IDLE）时必须正常重载，否则数字会永久停在占位
            if (statsPhase == STATS_IDLE) {
                loadKeyListLocalOnly(this::applyLocalDefaults);
                Log.d("MainActivity", "onResume: stats not ready, full reload");
            } else {
                loadKeyListLocalOnly(items -> applyLocalDefaults(items, false));
                Log.d("MainActivity", "onResume: regroup local only from group manage (no chain)");
            }
        } else {
            // 其他情况（如从日志查看返回），不刷新
            Log.d("MainActivity", "onResume: no refresh");
        }

        // 离开期间被判空闲上锁的：回到前台再补弹，后台那会儿不该创建 Dialog
        if (pendingIdleUnlock) showIdleUnlockDialog();
        // 子页面可能已就地解锁（改密、批量充值页验密）：副标题要从「已锁定」切回来
        else refreshStatusSubtitle();
    }

    /**
     * 标记：下一次 onResume 跳过统计刷新（子页已经回填好数据时用）。
     *
     * <p>三个刷新标志互斥：只保留最后一次设置。否则从菜单进页时预置了
     * {@code refreshLocalOnlyOnResume}，子页 {@code onPause} 再选“不拉网络”也盖不住旧标志。</p>
     */
    public void setSkipRefreshOnResume() {
        skipRefreshOnResume = true;
        refreshLocalOnlyOnResume = false;
        refreshGroupOnlyOnResume = false;
    }

    /** 标记：下一次 onResume 只重读本地清单并重拉链上统计（私钥增删/启用开关/批量交易后） */
    public void setRefreshLocalOnlyOnResume() {
        refreshLocalOnlyOnResume = true;
        skipRefreshOnResume = false;
        refreshGroupOnlyOnResume = false;
    }

    /** 标记：下一次 onResume 只重新分组、不拉链上统计（分组名/编号/排序/主号等纯本地变更） */
    public void setRefreshGroupOnlyOnResume() {
        refreshGroupOnlyOnResume = true;
        skipRefreshOnResume = false;
        refreshLocalOnlyOnResume = false;
    }

    /** 批量任务结束回调：无论成败都按链上真实状态重拉一次统计（共建贡献/授权/余额都变了） */
    @Override
    public void onBatchResult(java.util.Map<String, ForgeContractApi.ForgeStatus> statuses) {
        // 批量任务结束后直接用链上最新数据刷新账号列表
        loadStatsOverview();
    }

    /**
     * 任务整体结束（含停止/异常提前收尾）：重拉链上统计。
     *
     * <p>入场/领取会改账号的余额/体力/队列状态，任务期间主屏展示的是旧值，
     * 不收尾刷新用户就看不到操作效果；{@link #loadStatsOverview} 内部已自切线程，
     * 任务线程直调安全。</p>
     */
    @Override
    public void onTaskFinished(String type) {
        loadStatsOverview();
    }

    /**
     * 单账号失败留档：按编号反查分组名，写一条失败记录供失败日志页展示。
     *
     * <p>纯记录行为，不弹提示也不改列表状态（失败提醒由任务自身写运行日志完成），
     * 写库失败直接忽略，不能因为归档出问题影响主流程。</p>
     */
    @Override
    public void onKeyFailure(String keyNo, String failType, String reason) {
        com.dt.util.AppExecutors.get().networkIO().execute(() -> {
            try {
                String today = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
                // 查找对应的 groupNo
                String groupNo = "";
                for (KeyListItem item : keyListItemList) {
                    String no = (item.customCode != null && !item.customCode.isEmpty())
                            ? item.customCode : item.displayNo;
                    if (no.equals(keyNo)) {
                        groupNo = item.groupNo != null ? item.groupNo : "";
                        break;
                    }
                }
                // 失败留档（日志中亦有记录），不再驱动任何 UI
                AppLogDbHelper.getInstance(this).insertFailure(0, keyNo, groupNo, today, failType, reason);
            } catch (Exception ignored) {}
        });
    }

    // endregion

    // region 统计与同步

    // 列表里的有效地址数（调试模式=地址池行数）：汇总栏「地址·X 个」的计数
    private static int countAddresses(List<KeyListItem> items) {
        int n = 0;
        for (KeyListItem it : items) {
            if (it != null && it.address != null && !it.address.isEmpty()) n++;
        }
        return n;
    }

    // 私钥管理变更/冷启动回调：数据库最新结构立即上屏；
    // 未变更地址继承已加载的链上数值（避免归零闪烁），新增地址零值兜底；汇总栏按合并值重算；随后链上异步回填
    private void applyLocalDefaults(List<AccountStatsAdapter.DisplayItem> items) {
        applyLocalDefaults(items, true);
    }

    private void applyLocalDefaults(List<AccountStatsAdapter.DisplayItem> items, boolean repullChain) {
        Map<String, AccountStatsAdapter.AccountStatsItem> oldMap = accountStatsAdapter.snapshotAccountItems();
        for (AccountStatsAdapter.DisplayItem d : items) {
            AccountStatsAdapter.AccountStatsItem item = d.account;
            if (item == null) continue;
            AccountStatsAdapter.AccountStatsItem old = oldMap.get(item.address);
            if (old != null) {
                item.ftBalance = old.ftBalance;
                item.stamina = old.stamina;
                item.arenaClaimable = old.arenaClaimable;
                item.ftAllowance = old.ftAllowance;
                item.inQueue = old.inQueue;
                item.hasJoined = old.hasJoined;
                item.paused = old.paused;
                item.vestingStartTime = old.vestingStartTime;
                item.waitingCount = old.waitingCount;
                item.entryFee = old.entryFee;
                item.gamesToday = old.gamesToday;
                item.bannerCount = old.bannerCount;
                item.bannerActiveCount = old.bannerActiveCount;
                item.mineClaimable = old.mineClaimable;
                item.lineageClaimable = old.lineageClaimable;
                item.stipendClaimable = old.stipendClaimable;
                item.sectClaimable = old.sectClaimable;
                // 胶囊就绪态随数值一起继承：旧行已查完就直接显继承来的真值，
                // 否则值接过来了却按占位画，重新发明一遍闪烁问题
                item.tagsReady = old.tagsReady;
                item.pending = old.pending;
                item.unknown = old.unknown;
            } else {
                // 从未查过的地址：零值只是占位，标成“同步中”（不是查不到），别当成真实的 0
                item.pending = true;
            }
        }
        accountStatsAdapter.setItems(items);
        int addrCount = countAddresses(getDisplayKeyItems());
        // 标签里直接写出地址数：与各数值位（入场费/排队/FT 余额/可领）并列，不写出来容易被误读
        statsBinder.setEnterLabel(addrCount);
        // 分组变更不重拉链上：行值已全部继承自旧数据，直接按就绪态展示，不走占位符（失败态保留，不当成已加载）
        if (!repullChain && statsPhase != STATS_FAILED) statsPhase = STATS_READY;
        if (statsPhase == STATS_READY) {
            statsBinder.refreshSummary(accountStatsAdapter.accountItems(), addrCount);
        } else if (statsPhase == STATS_FAILED) {
            showStatsUnavailable();
        } else {
            // 首轮链上统计还没回来：数值位一律占位（进度由汇总行下方的细进度条表达），
            // 别把占位 0 当成真实合计
            statsBinder.showPlaceholders();
        }
        if (repullChain) {
            loadStatsOverview();
        } else {
            // 分组变更无需重拉：沿用继承来的链上值，落到就绪态并撤掉同步条、重算按钮可用性
            showSyncBar(false);
            applyButtonEnabledState();
        }
    }

    // 统计不可用：汇总栏改成提示语兼重试入口（实现已移至 MainStatsBinder，这里保留同名转调桩）
    private void showStatsUnavailable() {
        statsBinder.showStatsUnavailable();
    }

    // 同步细进度条开关（实现已移至 MainStatsBinder，这里保留同名转调桩）
    private void showSyncBar(boolean show) {
        statsBinder.showSyncBar(show);
    }

    /**
     * 同步进度条按比例推进（实现已移至 MainStatsBinder，这里保留同名转调桩）。
     */
    private void updateSyncProgress(int doneUnits, int totalUnits) {
        statsBinder.updateSyncProgress(doneUnits, totalUnits);
    }

    /** 把屏上已有的账号统计快照给其他页（子页用来继承已加载的竞技场数值，避免重复请求链上） */
    public Map<String, AccountStatsAdapter.AccountStatsItem> getAccountStatsSnapshot() {
        return accountStatsAdapter.snapshotAccountItems();
    }

    /**
     * 只加载本地私钥清单，不触发任何 RPC：读库 → 去重 → 按自定义排序 → 拼 KeyListItem
     * → 同一线程内直接构建占位统计列表，最后一次 runOnUiThread 上屏。
     *
     * <p>这样做的目的：冷启动先出结构与零值，毫秒级可交互；链上数值由 {@code loadStatsOverview}
     * 异步回填。清单只在主线程整体替换，避免 UI 线程读到后台清空一半的集合。</p>
     *
     * <p>清单换新后会把 {@code statsSeq} 自增作废在途的旧统计，并把 {@code statsPhase} 重置回 IDLE，
     * 按钮重新进入「等统计回填」状态。调试模式下展示源换成固定地址池，但真实清单不动。</p>
     */
    private void loadKeyListLocalOnly(StatsReadyCallback onLoaded) {
        com.dt.util.AppExecutors.get().networkIO().execute(() -> {
            List<AccountStatsAdapter.DisplayItem> placeholderItems = new ArrayList<>();
            List<KeyListItem> newItems = new ArrayList<>();
            boolean ok = true;
            try {
                // 元数据实例：读清单不解密，所以会话过期也照常出数据（走会话门会整页变空）
                KeyStoreManager mgr = metaManager;
                List<KeyStoreManager.KeyEntry> originEntryList = mgr.loadKeyEntryList();

                List<KeyStoreManager.KeyEntry> unique = new ArrayList<>();
                for (KeyStoreManager.KeyEntry e : originEntryList) {
                    boolean dup = false;
                    for (KeyStoreManager.KeyEntry u : unique) {
                        if (u.id == e.id) { dup = true; break; }
                    }
                    if (!dup) unique.add(e);
                }

                List<Long> customSortIds = mgr.getCustomSortIdList();
                List<KeyStoreManager.KeyEntry> sorted = new ArrayList<>();
                for (Long sortId : customSortIds) {
                    for (KeyStoreManager.KeyEntry e : unique) {
                        if (e.id == sortId) { sorted.add(e); break; }
                    }
                }
                for (KeyStoreManager.KeyEntry e : unique) {
                    boolean exist = false;
                    for (KeyStoreManager.KeyEntry s : sorted) {
                        if (s.id == e.id) { exist = true; break; }
                    }
                    if (!exist) sorted.add(e);
                }

                for (int i = 0; i < sorted.size(); i++) {
                    KeyStoreManager.KeyEntry entry = sorted.get(i);
                    KeyListItem item = new KeyListItem();
                    item.keyId = entry.id;
                    item.seqNo = i + 1;
                    item.displayNo = String.format(Locale.getDefault(), "%03d", entry.id);
                    item.cipherText = entry.cipherText;
                    item.address = entry.address;
                    item.isUsable = true;
                    item.isChecked = true;
                    item.customCode = entry.customCode;
                    item.groupNo = entry.groupNo;
                    item.enabled = entry.enabled;
                    newItems.add(item);
                }

                // 调试专用：主界面展示行改为地址池全部地址（按分组平分，与私钥数量无关）；
                // 只影响展示与统计，不动真实清单，批量任务仍按真实私钥执行
                debugKeyItems = MainDataLoader.buildDebugKeyItems(this);
                // 清单还没交给主线程，展示源只能从本地变量取（getDisplayKeyItems 读的是旧字段）
                List<KeyListItem> displaySource = new ArrayList<>();
                if (debugKeyItems != null && !debugKeyItems.isEmpty()) {
                    displaySource.addAll(debugKeyItems);
                } else {
                    displaySource.addAll(newItems);
                }

                // 同一线程内立即构建占位展示列表（数据库分组 + 零值默认），避免额外线程跳转
                List<AccountStatsAdapter.AccountStatsItem> statItems = new ArrayList<>();
                for (KeyListItem keyItem : displaySource) {
                    if (!keyItem.enabled) continue;
                    String addr = keyItem.address;
                    if (addr == null || addr.isEmpty()) continue;
                    String name = (keyItem.customCode != null && !keyItem.customCode.isEmpty())
                            ? keyItem.customCode : keyItem.displayNo;
                    AccountStatsAdapter.AccountStatsItem statItem =
                            new AccountStatsAdapter.AccountStatsItem(name, addr);
                    statItem.groupNo = keyItem.groupNo;
                    statItems.add(statItem);
                }
                placeholderItems = groupStatsItems(statItems);
            } catch (Exception e) {
                ok = false;
                Log.e("MainActivity", "loadKeyListLocalOnly error", e);
            }
            final List<AccountStatsAdapter.DisplayItem> fItems = placeholderItems;
            final List<KeyListItem> fNewItems = newItems;
            final boolean fOk = ok;
            runOnUiThread(() -> {
                if (!fOk) {
                    // 读库失败时不动界面：旧实现照样 clear 再装空列表，
                    // 用户看到的就是「库里明明有私钥，界面一个不剩」+ 点按钮报「没有启用密钥」
                    appendUiLog(null, "错误：读取本地密钥清单失败，界面保留上次数据");
                    // 失败也算「本地已就绪」：否则按钮会永久置灰，用户连重试入口都没有
                    accountDataReady = true;
                    applyButtonEnabledState();
                    return;
                }
                // 清单在主线程整体替换：后台线程 clear/add 会让 UI 线程读到半成品（并发修改集合）
                keyListItemList.clear();
                keyListItemList.addAll(fNewItems);
                // 清单换新：在途的旧统计作废，按钮重新进入“等统计回填”状态
                statsSeq.incrementAndGet();
                statsPhase = STATS_IDLE;
                // 本地清单已就绪（含“空清单/读失败”）；链上统计另由 statsPhase 单独门控
                accountDataReady = true;
                applyButtonEnabledState();
                if (onLoaded != null) onLoaded.onReady(fItems);
            });
        });
    }

    /**
     * 按分组把统计行摊平成「分组头 + 账号行」。
     *
     * <p>分组顺序跟分组表走，空组不占位；groupNo 为空或指向已删分组的行统一归入「未分组」。
     * 会查数据库取分组名，只能在后台线程调用。</p>
     */
    private List<AccountStatsAdapter.DisplayItem> groupStatsItems(List<AccountStatsAdapter.AccountStatsItem> statItems) {
        List<String> groupNames = AppLogDbHelper.getInstance(this).queryAllGroups();
        Map<String, List<AccountStatsAdapter.AccountStatsItem>> groupMap = new java.util.LinkedHashMap<>();
        for (String g : groupNames) groupMap.put(g, new ArrayList<>());
        List<AccountStatsAdapter.AccountStatsItem> ungrouped = new ArrayList<>();
        for (AccountStatsAdapter.AccountStatsItem item : statItems) {
            String group = (item.groupNo != null && !item.groupNo.isEmpty()) ? item.groupNo : null;
            if (group != null && groupMap.containsKey(group)) {
                groupMap.get(group).add(item);
            } else {
                ungrouped.add(item);
            }
        }
        List<AccountStatsAdapter.DisplayItem> displayItems = new ArrayList<>();
        for (Map.Entry<String, List<AccountStatsAdapter.AccountStatsItem>> me : groupMap.entrySet()) {
            if (!me.getValue().isEmpty()) {
                displayItems.add(AccountStatsAdapter.DisplayItem.header(me.getKey()));
                for (AccountStatsAdapter.AccountStatsItem ai : me.getValue()) {
                    displayItems.add(AccountStatsAdapter.DisplayItem.account(me.getKey(), ai));
                }
            }
        }
        if (!ungrouped.isEmpty()) {
            String ungroupedName = getString(R.string.common_ungrouped);
            displayItems.add(AccountStatsAdapter.DisplayItem.header(ungroupedName));
            for (AccountStatsAdapter.AccountStatsItem ai : ungrouped) {
                displayItems.add(AccountStatsAdapter.DisplayItem.account(ungroupedName, ai));
            }
        }
        return displayItems;
    }

    /**
     * 链上统计回填（逐地址预检快照 + 赏功五类查询，一波分片查询）。
     *
     * <p>全局位（暂停/开赛时间/入场费/排队人数/奖励纪元首日/最新块时间戳/gasPrice）只查一次，
     * 随后每地址一次 {@code fetchPreview}（体力/队列/入座/FT 余额/授权/擂台可领，附 DAI 网络费）+ 赏功四类
     * （帅旗/师承/封赏/宗门）+ 今日局数/帅旗数，按 {@code STATS_CHUNK_SIZE} 分批，
     * 每片回来立即回填并刷新汇总，首片到达就放开按钮，地址多时不用等到底。</p>
     *
     * <p>并发保护：每次进入自增 {@code statsSeq}，回调里比对序号，过期请求直接丢，
     * 避免旧请求把新数据盖回去。全部地址都查不到时降级为 {@code STATS_FAILED}，
     * 汇总栏变成重试入口。</p>
     */
    private void loadStatsOverview() {
        final int seq = statsSeq.incrementAndGet();
        // 立刻切回“同步中”：一箭双雕——
        // ① 汇总栏在失败态下兼作重试入口，双击时第二击看到的不再是 FAILED，不会并发拉两轮 RPC；
        // ② 副标题会显示“链上数据同步中…”，与真实正在发生的事一致
        statsPhase = STATS_IDLE;
        final List<KeyListItem> enabledList = getDisplayKeyItems();
        // 整列表同步的唯一信号：顶部细进度条（行上不写任何进度）；
        // onBatchResult 等回调不保证在主线程，这里统一回到 UI 线程操作 View
        runOnUiThread(() -> showSyncBar(true));
        if (enabledList.isEmpty()) {
            // 没有可查账号：不存在“数据没查完”，直接放行到点击时的“无启用密钥”提示
            statsPhase = STATS_READY;
            runOnUiThread(() -> showSyncBar(false));
            applyButtonEnabledState();
            return;
        }

        // 行结构已由 applyLocalDefaults 建好（pending 行），这里只做数值回填：
        // 分批到达就分批刷新，不再等全部地址查完再整表替换
        final List<AccountStatsAdapter.AccountStatsItem> rows = accountStatsAdapter.accountItems();

        com.dt.util.AppExecutors.get().networkIO().execute(() -> {
            Web3j web3j = null;
            try {
                web3j = Web3AndroidUtil.dialAny();

                List<String> addrs = new ArrayList<>();
                for (KeyListItem item : enabledList) {
                    if (item.address != null && !item.address.isEmpty()) {
                        addrs.add(item.address);
                    }
                }
                final int total = addrs.size();

                // 同一地址可能对应多行（重复导入），回填时逐行都要写
                Map<String, List<AccountStatsAdapter.AccountStatsItem>> byAddr =
                        new java.util.HashMap<>();
                for (AccountStatsAdapter.AccountStatsItem it : rows) {
                    if (it.address == null || it.address.isEmpty()) continue;
                    List<AccountStatsAdapter.AccountStatsItem> bucket = byAddr.get(it.address);
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        byAddr.put(it.address, bucket);
                    }
                    bucket.add(it);
                }

                int done = 0, unknownTotal = 0;

                // 没有可查地址（行没有地址）：等同于无需同步，必须显式置 READY，
                // 否则门控会一直停在 IDLE，按钮永远不可点
                if (total == 0) {
                    runOnUiThread(() -> {
                        if (seq != statsSeq.get()) return;
                        statsPhase = STATS_READY;
                        showSyncBar(false);
                        applyButtonEnabledState();
                        refreshSummary(rows, 0);
                    });
                    return;
                }

                // 全局位先查一次：暂停/开赛时间/入场费/排队人数对所有地址同值，
                // 每号预检时透传，不再重复发 RPC；奖励纪元首日 + 最新块时间戳算出相对 day，
                // 供「今日局数」与「封赏窗口」判定（赏功账本的 day 参数都是相对 day 口径）
                final boolean pausedTask = ArenaContractApi.callPaused(web3j);
                final BigInteger vestingStartTask = ArenaContractApi.callVestingStartTime(web3j);
                final BigInteger feeTask = ArenaContractApi.callEntryFee(web3j);
                final BigInteger waitingTask = ArenaContractApi.callWaitingCount(web3j);
                final BigInteger genesisDayTask = ArenaContractApi.callGenesisUtcDay(web3j);
                BigInteger blockTs = ArenaContractApi.callLatestBlockTimestamp(web3j);
                if (blockTs.compareTo(BigInteger.ZERO) == 0) {
                    // 时间戳拿不到回退本机时间：展示层容错，不因此废掉整轮统计
                    blockTs = BigInteger.valueOf(System.currentTimeMillis() / 1000L);
                }
                final long relDay = Math.max(0L,
                        blockTs.divide(BigInteger.valueOf(86400L)).subtract(genesisDayTask).longValue());
                // 全局 gasPrice：每号预检据此算「approve + joinGame 两笔」的 DAI 网络费上限，
                // 与入场任务同口径；查失败按 null（DAI 不参与判定，不把行误标成缺网络费）
                final BigInteger statsGasPrice =
                        Web3AndroidUtil.rpcGasPriceQuietly(web3j);

                // 逐地址预检快照 + 赏功五类查询、分片回填；首片回来就放开按钮，
                // 地址多时用户不必盯着“同步中”等到底
                for (int start = 0; start < total; start += FuntangConfig.STATS_CHUNK_SIZE) {
                    int end = Math.min(start + FuntangConfig.STATS_CHUNK_SIZE, total);
                    final List<String> slice = new ArrayList<>(addrs.subList(start, end));
                    final Map<String, ArenaContractApi.JoinPreview> part = new java.util.HashMap<>();
                    final Map<String, RewardSnapshot> rewardPart = new java.util.HashMap<>();
                    for (String addr : slice) {
                        try {
                            part.put(addr, ArenaContractApi.fetchPreview(
                                    web3j, addr, pausedTask, vestingStartTask, statsGasPrice));
                            rewardPart.put(addr, fetchRewardSnapshot(web3j, addr, relDay));
                        } catch (Exception ignore) {
                            // 单地址预检失败不进 map：下方统一标 unknown，不伪造 0
                        }
                    }
                    done += slice.size();
                    for (String addr : slice) {
                        if (!part.containsKey(addr)) unknownTotal++;
                    }

                    final int fDone = done;
                    runOnUiThread(() -> {
                        if (seq != statsSeq.get()) return;   // 已被更新的请求取代
                        applyArenaChunk(byAddr, slice, part, rewardPart, waitingTask, feeTask);
                        // 首片到达就放开按钮：后面的分片继续在后台补齐
                        if (statsPhase != STATS_READY) {
                            statsPhase = STATS_READY;
                            applyButtonEnabledState();
                        }
                        accountStatsAdapter.notifyStatsChanged();
                        refreshSummary(rows, total);
                        updateSyncProgress(fDone, total);
                    });
                }

                // 一个地址都没拿到：等同于“查不到”，降级为失败态
                if (total > 0 && unknownTotal == total) {
                    runOnUiThread(() -> {
                        if (seq != statsSeq.get()) return;
                        statsPhase = STATS_FAILED;
                        showStatsUnavailable();
                        applyButtonEnabledState();
                        appendUiLog(null, "链上未返回任何账号数据，请点击汇总栏重试");
                    });
                    return;
                }

                final int fUnknown = unknownTotal;
                runOnUiThread(() -> {
                    if (seq != statsSeq.get()) return;
                    refreshSummary(rows, total);
                    // 一波结束：进度条退场，界面回到静止态
                    showSyncBar(false);
                    if (fUnknown > 0) {
                        appendUiLog(null, "有 " + fUnknown + " 个账号链上预检未返回，已标记为未查到");
                    }
                });

            } catch (Exception e) {
                Log.e("StatsOverview", "加载失败", e);
                final String msg = Web3AndroidUtil.safeMessage(e);
                runOnUiThread(() -> {
                    if (seq != statsSeq.get()) return;
                    showSyncBar(false);
                    appendUiLog(null, "加载统计失败：" + msg);
                    // 已有成功结果时（手动/任务后刷新失败）保留旧数据，不打断操作；
                    // 首轮就失败则保持禁用，汇总栏给出重试入口
                    if (statsPhase != STATS_READY) {
                        statsPhase = STATS_FAILED;
                        showStatsUnavailable();
                    }
                    applyButtonEnabledState();
                });
            } finally {
                if (web3j != null) {
                    try { web3j.shutdown(); } catch (Exception ignore) {}
                }
            }
        });
    }

    /**
     * 单地址赏功快照：擂台可领已随 {@code fetchPreview} 拉回（arenaClaimable），
     * 这里补齐帅旗/师承/封赏/宗门四类可领与今日局数/帅旗数两个数值列。
     */
    private static class RewardSnapshot {
        /** 帅旗日赏可领（views.previewMiningRights，wei） */
        BigInteger mineClaimable = BigInteger.ZERO;
        /** 帅旗总数（BannerLedger.bannerCountOf） */
        BigInteger bannerCount = BigInteger.ZERO;
        /** 当前有效帅旗数（BannerLedger.activeCountOf），与累计 bannerCount 对照 */
        BigInteger bannerActiveCount = BigInteger.ZERO;
        /** 师承奖励可领（LineageLedger.lineageClaimableOf，wei） */
        BigInteger lineageClaimable = BigInteger.ZERO;
        /** 御赐封赏可领（获旗日窗口开放时的开平方份额 × 单份额度，wei） */
        BigInteger stipendClaimable = BigInteger.ZERO;
        /** 宗门大奖可领（SectLedger.sectClaimableOf，wei） */
        BigInteger sectClaimable = BigInteger.ZERO;
        /** 今日已打局数（BannerLedger.gamesPlayedOnDayOf，相对 day） */
        BigInteger gamesToday = BigInteger.ZERO;
    }

    /**
     * 拉一个地址的赏功快照（全部只读 eth_call，任一单项失败按 0 处理不抛异常，
     * 与 {@code fetchPreview} 的容错口径一致）。
     *
     * @param relDay 相对 day（utcDay - genesisUtcDay），由最新块时间戳算好传入
     */
    private static RewardSnapshot fetchRewardSnapshot(Web3j web3j, String addr, long relDay) {
        RewardSnapshot s = new RewardSnapshot();
        s.mineClaimable = ArenaContractApi.callMiningRights(web3j, addr);
        s.bannerCount = ArenaContractApi.callBannerCount(web3j, addr);
        s.bannerActiveCount = ArenaContractApi.callBannerActiveCount(web3j, addr);
        s.lineageClaimable = ArenaContractApi.callLineageClaimable(web3j, addr);
        s.stipendClaimable = ArenaContractApi.callStipendClaimable(web3j, addr, relDay);
        s.sectClaimable = ArenaContractApi.callSectClaimable(web3j, addr);
        s.gamesToday = ArenaContractApi.callGamesPlayedOnDay(web3j, addr, relDay);
        return s;
    }

    /**
     * 把一片入场预检快照 + 赏功快照写回对应行（主线程调用）。
     *
     * <p>同一地址可能对应多行（重复导入），按地址建桶后逐行都写；
     * 本片没返回的地址标 {@code unknown} 并保留行，不清掉已有展示位置。
     * 入场费/排队人数是全局位，直接随片带进来（所有行同值）。</p>
     */
    private void applyArenaChunk(
            Map<String, List<AccountStatsAdapter.AccountStatsItem>> byAddr,
            List<String> slice,
            Map<String, ArenaContractApi.JoinPreview> part,
            Map<String, RewardSnapshot> rewardPart,
            BigInteger waitingCount, BigInteger entryFee) {
        for (String addr : slice) {
            List<AccountStatsAdapter.AccountStatsItem> bucket = byAddr.get(addr);
            if (bucket == null) continue;
            ArenaContractApi.JoinPreview p = part.get(addr);
            RewardSnapshot r = rewardPart.get(addr);
            for (AccountStatsAdapter.AccountStatsItem it : bucket) {
                it.pending = false;
                if (p == null) {
                    // 本片没返回这个地址：标未查到，保留行，不清掉之前的展示位置
                    it.unknown = true;
                } else {
                    it.unknown = false;
                    it.ftBalance = p.ftBalance;
                    it.stamina = p.stamina;
                    it.arenaClaimable = p.arenaClaimable;
                    it.ftAllowance = p.ftAllowance;
                    it.inQueue = p.inQueue;
                    it.hasJoined = p.hasJoined;
                    it.paused = p.paused;
                    it.vestingStartTime = p.vestingStartTime;
                    it.waitingCount = waitingCount;
                    it.entryFee = entryFee;
                    // DAI 网络费两项随快照带回：没查到保持 null，joinable() 不参与判定
                    it.gasTokenBalance = p.gasTokenBalance;
                    it.needGas = p.needGas;
                    if (r != null) {
                        it.mineClaimable = r.mineClaimable;
                        it.bannerCount = r.bannerCount;
                        it.bannerActiveCount = r.bannerActiveCount;
                        it.lineageClaimable = r.lineageClaimable;
                        it.stipendClaimable = r.stipendClaimable;
                        it.sectClaimable = r.sectClaimable;
                        it.gamesToday = r.gamesToday;
                    }
                    // 预检与赏功列已全部回填：胶囊与状态徽章从占位切到真值
                    it.tagsReady = true;
                }
            }
        }
    }

    /**
     * 按当前已回填的行重算汇总栏（实现已移至 MainStatsBinder，这里保留同名转调桩）。
     */
    private void refreshSummary(List<AccountStatsAdapter.AccountStatsItem> rows, int total) {
        statsBinder.refreshSummary(rows, total);
    }

    // 调试专用探针（领取链路调试完毕，整体注释停用；往后需要时整段取消注释）
    // 固定地址复现领取流程的只读查询链，每步打日志定位崩溃点；全程只读，不涉及私钥与签名

    /** 主界面展示/统计口径：调试开关打开时用地址池展开行（与私钥数量无关），否则用真实启用私钥 */
    private List<KeyListItem> getDisplayKeyItems() {
        List<KeyListItem> debug = debugKeyItems;
        if (FuntangConfig.DEBUG_FIXED_ADDR_ENABLE && debug != null && !debug.isEmpty()) return debug;
        return getEnabledKeyItems();
    }

    /** 全量账号列表（含禁用/主号），供充值预览等只观察的场景使用 */
    public List<KeyListItem> getAllKeyItems() {
        return keyListItemList;
    }
    // endregion

}
