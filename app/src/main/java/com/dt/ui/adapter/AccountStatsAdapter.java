package com.dt.ui.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.dt.R;
import com.dt.contract.ArenaContractApi;
import com.dt.model.FuntangConfig;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 账号统计列表适配器：把「分组头 + 账号行」摊平成单列表，分组头负责折叠/展开。
 *
 * <p>口径为凌烟阁竞技场（对标 wlClient 主界面的「地址 + 胶囊」模式）：一行展示某地址的
 * FT 余额、体力（上限=12+帅旗加成，动态）、今日局数、帅旗数与赏功合计，胶囊为赏功阁五类可领
 * （擂台/帅旗/师承/封赏/宗门），数据源是竞技场与各奖励账本的只读查询（{@code fetchPreview}
 * + 赏功账本 eth_call），全部直连链上、无后端依赖。共建数据不在此列表展示，归「共建管理」页。</p>
 *
 * <p>职责边界：只做展示与折叠态维护，「可入场」判定是复用 {@link ArenaContractApi#previewJoin}
 * 的纯本地计算（不发 RPC），统计口径与排序全部由页面算好后以 {@code DisplayItem} 列表塞进来；
 * 适配器不查链、不读存储。</p>
 *
 * <p>展开状态按分组名存在 {@code expandedMap} 里，刷新数据时保持用户当前的展开结果，
 * 避免每次定时刷新都把分组弹回默认状态。</p>
 */
public class AccountStatsAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    /** 分组头行：显示分组名、人数与折叠箭头，点击切换折叠 */
    private static final int TYPE_HEADER = 0;
    /** 账号行：一行一个账号的链上竞技场统计 */
    private static final int TYPE_ACCOUNT = 1;

    /**
     * 分组胶囊颜色盘。同一分组名按 hash 取模，颜色在同一次运行内稳定；
     * 不依赖分组顺序，重命名才会换色。
     */
    private static final int[] BADGE_COLORS = {
            0xFF5C6BC0, 0xFF26A69A, 0xFFEF5350, 0xFFAB47BC,
            0xFF42A5F5, 0xFFFFA726, 0xFF66BB6A, 0xFFEC407A,
            0xFF8D6E63, 0xFF78909C
    };
    // region 数据源与分组状态

    /**
     * 账号行点击回调（预留：详情页尚未提供时可不设置，行为是整行不可点）。
     * 只在账号行（TYPE_ACCOUNT）触发，分组头行的折叠点击不走这里。
     */
    public interface OnAccountClickListener {
        void onAccountClick(AccountStatsItem item);
    }

    /** 页面设置的行点击监听，null 时账号行不可点 */
    private OnAccountClickListener accountClickListener;

    /** 装配账号行点击回调 */
    public void setOnAccountClickListener(OnAccountClickListener listener) {
        this.accountClickListener = listener;
    }

    /** 页面塞进来的完整数据（含所有分组与账号），用于计数与回填 */
    private final List<DisplayItem> allList = new ArrayList<>();
    /** 实际交给 RecyclerView 的可见列表：折叠的分组只保留组头 */
    private final List<DisplayItem> visibleList = new ArrayList<>();
    /** 分组名 → 是否展开；LinkedHashMap 保证组头顺序与传入顺序一致 */
    private final Map<String, Boolean> expandedMap = new LinkedHashMap<>();

    // endregion

    // region 数据模型

    /** 主界面一个账号行的数据快照：链上竞技场预检数值 + 赏功五类可领 + 展示用名称，不含密文与私钥 */
    public static class AccountStatsItem {
        /** 展示用标签（优先自定义编号，没填用 3 位 displayNo） */
        public String name;
        /** 账号地址，也是与链上结果匹配的 key */
        public String address;
        /** FT（funtang）余额（wei） */
        public BigInteger ftBalance;
        /** 当前可用体力（0 = 今日已打满，每日 12） */
        public BigInteger stamina;
        /** RewardLedger 上可领取的竞技场奖励（wei，赏功·擂台） */
        public BigInteger arenaClaimable;
        /** 钱包对 Arena 的 FT 授权额度（wei，入场预检用，不展示） */
        public BigInteger ftAllowance;
        /** 是否还在等待队列中（是则不能再入场） */
        public boolean inQueue;
        /** 是否已参与当前场次（是则不能再入场） */
        public boolean hasJoined;
        /** 合约是否暂停 */
        public boolean paused;
        /** Vesting {@code startTime()}：0 = 游戏未开放；大于当前时间 = 未到开赛时间 */
        public BigInteger vestingStartTime;
        /** 等待队列当前人数（全局位，所有地址同值） */
        public BigInteger waitingCount;
        /** 入场费（wei，全局位，所有地址同值） */
        public BigInteger entryFee;
        /** 今日已打局数（BannerLedger {@code gamesPlayedOnDayOf}，相对 day） */
        public BigInteger gamesToday;
        /** 帅旗总数（BannerLedger {@code bannerCountOf}） */
        public BigInteger bannerCount;
        /** 当前有效帅旗数（BannerLedger {@code activeCountOf}）：与累计对照，化掉/失效后有效数会小于累计 */
        public BigInteger bannerActiveCount;
        /** 帅旗日赏可领（views {@code previewMiningRights}，wei） */
        public BigInteger mineClaimable;
        /** 师承奖励可领（LineageLedger {@code lineageClaimableOf}，wei，窗口未开为 0） */
        public BigInteger lineageClaimable;
        /** 御赐封赏可领（获旗日窗口开放时的开平方份额 × 单份额度，wei） */
        public BigInteger stipendClaimable;
        /** 宗门大奖可领（SectLedger {@code sectClaimableOf}，wei） */
        public BigInteger sectClaimable;
        /** DAI（Gas 币）余额（wei）；null = 本轮没查到，不参与入场判定 */
        public BigInteger gasTokenBalance;
        /** 一次入场最坏情况两笔的网络费上限开销（DAI wei，全局 gasPrice 口径，所有行同值） */
        public BigInteger needGas;
        /** 所属分组名，用于按组折叠与上色 */
        public String groupNo;
        /** 链上查询是否已对这行跑完：没跑完前胶囊统一占位，避免半屏混合态 */
        public boolean tagsReady;
        /** 本轮结果还没回来（首次上屏/刷新中）：数值显示占位，状态位留空 */
        public boolean pending;
        /** 本轮查询结束但链上没返回这个地址：显示“未查到” */
        public boolean unknown;

        /** 赏功合计 = 擂台/帅旗/师承/封赏/宗门五类可领之和（null 按 0，即未回填前为 0） */
        public BigInteger totalClaimable() {
            BigInteger sum = BigInteger.ZERO;
            if (arenaClaimable != null) sum = sum.add(arenaClaimable);
            if (mineClaimable != null) sum = sum.add(mineClaimable);
            if (lineageClaimable != null) sum = sum.add(lineageClaimable);
            if (stipendClaimable != null) sum = sum.add(stipendClaimable);
            if (sectClaimable != null) sum = sum.add(sectClaimable);
            return sum;
        }

        /**
         * 入场阻断原因（本地判定，复用 {@link ArenaContractApi#previewJoin} 的官方口径，
         * 纯本地计算不发 RPC）。null = 无阻断；查询没完成/没查到也返回 null，由
         * {@link #joinable()} 另行把关，避免把「没查到」误读成「可以入场」。
         */
        public String blockReason() {
            if (!tagsReady || pending || unknown) return null;
            ArenaContractApi.JoinPreview p = new ArenaContractApi.JoinPreview();
            p.entryFee = entryFee != null ? entryFee : FuntangConfig.ARENA_ENTRY_FEE;
            p.stamina = stamina != null ? stamina : BigInteger.ZERO;
            p.inQueue = inQueue;
            p.hasJoined = hasJoined;
            p.paused = paused;
            p.vestingStartTime = vestingStartTime != null ? vestingStartTime : BigInteger.ZERO;
            p.ftBalance = ftBalance != null ? ftBalance : BigInteger.ZERO;
            p.ftAllowance = ftAllowance != null ? ftAllowance : BigInteger.ZERO;
            p.arenaClaimable = arenaClaimable != null ? arenaClaimable : BigInteger.ZERO;
            // DAI 网络费口径：没查到（null）就留空不判，避免 RPC 抖动把行误标成缺 DAI
            p.gasTokenBalance = gasTokenBalance;
            p.needGas = needGas;
            return ArenaContractApi.previewJoin(p);
        }

        /** 是否具备入场条件：查询已完成且预检无阻断；未查完/未查到一律 false */
        public boolean joinable() {
            return tagsReady && !pending && !unknown && blockReason() == null;
        }

        /** 账号行数据构造：只存字段不做校验，调用方保证地址非空 */
        public AccountStatsItem(String name, String address) {
            this.name = name;
            this.address = address;
        }
    }

    /** 列表行：组头与账号行共用同一个实体，用 {@link #type} 区分 */
    public static class DisplayItem {
        /** 行类型，取值同 {@code TYPE_HEADER} / {@code TYPE_ACCOUNT} */
        public int type;
        /** 所属分组名：组头行直接显示，账号行用于折叠筛选与上色 */
        public String groupName;
        /** 账号数据；组头行为 null，绑定时必须先判 type 再取 */
        public AccountStatsItem account;

        /** 构造一个分组头行（type=TYPE_HEADER，不带账号数据） */
        public static DisplayItem header(String groupName) {
            DisplayItem d = new DisplayItem();
            d.type = TYPE_HEADER;
            d.groupName = groupName;
            return d;
        }

        /** 构造一个账号行（type=TYPE_ACCOUNT，必须带 account，否则绑定时会空指针） */
        public static DisplayItem account(String groupName, AccountStatsItem account) {
            DisplayItem d = new DisplayItem();
            d.type = TYPE_ACCOUNT;
            d.groupName = groupName;
            d.account = account;
            return d;
        }
    }

    // endregion

    // region 列表回调

    @Override
    public int getItemViewType(int position) {
        return visibleList.get(position).type;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        if (viewType == TYPE_HEADER) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_group_header, parent, false);
            return new HeaderVH(v);
        }
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_account_stats, parent, false);
        return new AccountVH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        DisplayItem item = visibleList.get(position);
        if (holder instanceof HeaderVH) {
            HeaderVH h = (HeaderVH) holder;
            h.tvGroupName.setText(item.groupName);
            h.viewColor.setBackgroundColor(getBadgeColor(item.groupName));
            int count = 0;
            int readyCount = 0;
            for (DisplayItem d : allList) {
                if (d.type == TYPE_ACCOUNT && d.groupName.equals(item.groupName)) {
                    count++;
                    // 可入场=预检跑完且无阻断；没查到的行不计数，也不拿占位状态凑数
                    if (d.account != null && d.account.joinable()) {
                        readyCount++;
                    }
                }
            }
            h.tvGroupCount.setText(h.itemView.getContext().getString(R.string.stats_group_count_fmt, count));
            // 组内可入场地址数：恒显示（不隐藏），全不可入场时显示「0 个可入场」
            h.tvGroupChampion.setVisibility(View.VISIBLE);
            h.tvGroupChampion.setText(
                    h.itemView.getContext().getString(R.string.stats_group_champion_fmt, readyCount));
            boolean expanded = expandedMap.getOrDefault(item.groupName, true);
            h.ivExpand.setRotation(expanded ? 90 : 0);
            h.itemView.setOnClickListener(v -> toggleGroup(item.groupName));
        } else if (holder instanceof AccountVH) {
            AccountVH a = (AccountVH) holder;
            a.bind(item.account);
            // 账号行整行可点（详情页入口）；分组头行的折叠在上方 header 分支单独处理
            if (accountClickListener != null && item.account != null) {
                a.itemView.setOnClickListener(v ->
                        accountClickListener.onAccountClick(item.account));
            } else {
                a.itemView.setOnClickListener(null);
                a.itemView.setClickable(false);
            }
        }
    }

    @Override
    public int getItemCount() {
        return visibleList.size();
    }

    // endregion

    // region 数据更新与分组展开

    /**
     * 整体换数据：保留各分组上一次的折叠态（新分组默认展开），再重建可见列表。
     * 定时刷新也走这里，所以不能把展开状态重置，否则用户每次刷新都会被弹回首屏形态。
     */
    public void setItems(List<DisplayItem> items) {
        Map<String, Boolean> prev = new LinkedHashMap<>(expandedMap);
        allList.clear();
        allList.addAll(items);
        expandedMap.clear();
        for (DisplayItem d : allList) {
            if (d.type == TYPE_HEADER) {
                Boolean p = prev.get(d.groupName);
                expandedMap.put(d.groupName, p != null ? p : true);
            }
        }
        rebuildVisibleList();
        notifyDataSetChanged();
    }

    /** 快照当前展示中的账号数据（地址→数据引用），供本地结构刷新时继承已加载的链上数值 */
    public Map<String, AccountStatsItem> snapshotAccountItems() {
        Map<String, AccountStatsItem> map = new java.util.HashMap<>();
        for (DisplayItem d : allList) {
            if (d.type == TYPE_ACCOUNT && d.account != null && d.account.address != null) {
                map.put(d.account.address, d.account);
            }
        }
        return map;
    }

    /** 当前展示中的账号行（引用直连：分批回填时直接写字段，再调 {@link #notifyStatsChanged}） */
    public List<AccountStatsItem> accountItems() {
        List<AccountStatsItem> out = new ArrayList<>();
        for (DisplayItem d : allList) {
            if (d.type == TYPE_ACCOUNT && d.account != null) out.add(d.account);
        }
        return out;
    }

    /** 局部回填后刷新：行结构不变、只改数值，不会打乱滚动位置 */
    public void notifyStatsChanged() {
        notifyDataSetChanged();
    }

    private void toggleGroup(String groupName) {
        expandedMap.put(groupName, !expandedMap.getOrDefault(groupName, true));
        rebuildVisibleList();
        notifyDataSetChanged();
    }

    /** 按展开状态摊平：折叠的组只留组头，组内账号不进可见列表 */
    private void rebuildVisibleList() {
        visibleList.clear();
        String currentGroup = null;
        boolean currentExpanded = true;
        for (DisplayItem item : allList) {
            if (item.type == TYPE_HEADER) {
                currentGroup = item.groupName;
                currentExpanded = expandedMap.getOrDefault(currentGroup, true);
                visibleList.add(item);
            } else if (currentExpanded) {
                visibleList.add(item);
            }
        }
    }

    /** 分组名的稳定取色：同一分组每次绑定颜色一致，不会随滚动变色 */
    private int getBadgeColor(String name) {
        return BADGE_COLORS[Math.abs(name.hashCode()) % BADGE_COLORS.length];
    }

    // endregion

    // region ViewHolder

    /** 分组头 ViewHolder：组名 + 可入场数 + 账号数 + 颜色条 + 展开箭头 */
    static class HeaderVH extends RecyclerView.ViewHolder {
        TextView tvGroupName, tvGroupCount, tvGroupChampion;
        View viewColor;
        ImageView ivExpand;

        HeaderVH(View v) {
            super(v);
            tvGroupName = v.findViewById(R.id.tv_group_name);
            tvGroupCount = v.findViewById(R.id.tv_group_count);
            tvGroupChampion = v.findViewById(R.id.tv_group_champion);
            viewColor = v.findViewById(R.id.view_color);
            ivExpand = v.findViewById(R.id.iv_expand);
        }
    }

    /** 账号行 ViewHolder：标签/地址/状态与竞技场数值位，具体取值在 bind 里回填 */
    static class AccountVH extends RecyclerView.ViewHolder {
        TextView tvName, tvAddr, tvStatusTag;
        TextView tvBalance, tvStamina, tvGames, tvBanners, tvRewards;
        /** 入场阻断提示条：体力/余额不足、未开赛等挡路原因出现时显示 */
        TextView tvHint;
        /** 赏功胶囊：擂台/帅旗/师承/封赏/宗门五颗金额胶囊，与官网赏功阁五 tab 对齐 */
        TextView tvTagArena, tvTagBanner, tvTagLineage, tvTagStipend, tvTagSect;

        AccountVH(@NonNull View itemView) {
            super(itemView);
            tvName = itemView.findViewById(R.id.tv_account_name);
            tvAddr = itemView.findViewById(R.id.tv_account_addr);
            tvStatusTag = itemView.findViewById(R.id.tv_status_tag);
            tvBalance = itemView.findViewById(R.id.tv_balance);
            tvStamina = itemView.findViewById(R.id.tv_entries);
            tvGames = itemView.findViewById(R.id.tv_today_champion);
            tvBanners = itemView.findViewById(R.id.tv_total_champion);
            tvRewards = itemView.findViewById(R.id.tv_prize);
            tvHint = itemView.findViewById(R.id.tv_lineage_hint);
            tvTagArena = itemView.findViewById(R.id.tv_tag_arena);
            tvTagBanner = itemView.findViewById(R.id.tv_tag_banner);
            tvTagLineage = itemView.findViewById(R.id.tv_tag_lineage);
            tvTagStipend = itemView.findViewById(R.id.tv_tag_stipend);
            tvTagSect = itemView.findViewById(R.id.tv_tag_sect);
        }

        void bind(AccountStatsItem item) {
            android.content.Context ctx = itemView.getContext();
            tvName.setText(item.name);

            if (item.address != null && item.address.length() > 10) {
                tvAddr.setText(item.address.substring(0, 6) + "..." +
                        item.address.substring(item.address.length() - 4));
            } else {
                tvAddr.setText(item.address != null ? item.address : ctx.getString(R.string.common_placeholder));
            }

            // 还没查到结果：批量查询是分片返回的，未回填的行整行降透明度做骨架化处理，
            // 让“未就绪”和“已就绪”一眼能分（对标大厂骨架屏）
            if (item.pending) {
                itemView.setAlpha(0.45f);
                tvStatusTag.setVisibility(View.GONE);
                tvStatusTag.setText("");
                placeholderValues();
                placeholderTags();
                return;
            }
            // 视图复用：非 pending 行必须把状态位与透明度恢复出来
            itemView.setAlpha(1f);
            tvStatusTag.setVisibility(View.VISIBLE);

            // 整行未查到：所有数值位显示 -- ，避免把“查不到”误读成“余额 0 / 不可入场”
            if (item.unknown) {
                tvStatusTag.setText(ctx.getString(R.string.stats_status_unknown));
                tvStatusTag.setBackgroundResource(R.drawable.bg_tag_red);
                placeholderValues();
                placeholderTags();
                tvHint.setVisibility(View.GONE);
                return;
            }

            bindStatusTag(item, ctx);
            bindValues(item);
            bindTags(item, ctx);

            // 入场阻断提示：未入座、未排队、体力还有余却仍被挡（未开放/未到开赛/
            // FT 余额不足）时把挡路原因挂出来；暂停/入座/排队/体力尽由状态标签表达，不再重复
            if (item.tagsReady && !item.paused && !item.hasJoined && !item.inQueue
                    && item.stamina != null && item.stamina.signum() > 0
                    && item.blockReason() != null) {
                tvHint.setVisibility(View.VISIBLE);
                tvHint.setText(item.blockReason());
            } else {
                tvHint.setVisibility(View.GONE);
            }
        }

        /** 数值五列统一占位（pending/unknown 行共用） */
        private void placeholderValues() {
            tvBalance.setText(R.string.common_placeholder);
            tvStamina.setText(R.string.common_placeholder);
            tvGames.setText(R.string.common_placeholder);
            tvBanners.setText(R.string.common_placeholder);
            tvRewards.setText(R.string.common_placeholder);
        }

        /** 状态标签：暂停/已入座/排队/体力尽优先，其余一律「未入场」 */
        private void bindStatusTag(AccountStatsItem item, android.content.Context ctx) {
            if (item.paused) {
                tvStatusTag.setText(ctx.getString(R.string.stats_status_joined));
                tvStatusTag.setBackgroundResource(R.drawable.bg_tag_red);
            } else if (item.hasJoined) {
                tvStatusTag.setText(ctx.getString(R.string.stats_status_seated));
                tvStatusTag.setBackgroundResource(R.drawable.bg_tag_green);
            } else if (item.inQueue) {
                tvStatusTag.setText(ctx.getString(R.string.stats_status_queued));
                tvStatusTag.setBackgroundResource(R.drawable.bg_tag_orange);
            } else if (item.stamina != null && item.stamina.signum() == 0) {
                tvStatusTag.setText(ctx.getString(R.string.stats_status_no_stamina));
                tvStatusTag.setBackgroundResource(R.drawable.bg_tag_red);
            } else {
                tvStatusTag.setText(ctx.getString(R.string.stats_status_not_entered));
                tvStatusTag.setBackgroundResource(R.drawable.bg_tag_gray);
            }
        }

        private void bindValues(AccountStatsItem item) {
            android.content.Context ctx = itemView.getContext();
            tvBalance.setText(formatToken(item.ftBalance));
            // 体力：X/上限，上限随有效帅旗动态（12+round(√有效旗×0.8)），避免「13/12」这类超出固定值的误导显示；没查到显占位
            if (item.stamina == null) {
                tvStamina.setText(R.string.common_placeholder);
            } else {
                tvStamina.setText(ctx.getString(R.string.account_stamina_fmt,
                        item.stamina.intValue(), dailyStaminaCap(item.bannerActiveCount)));
            }
            // 今日局数（BannerLedger.gamesPlayedOnDayOf，相对 day 口径）；没查到显占位
            if (item.gamesToday == null) {
                tvGames.setText(R.string.common_placeholder);
            } else {
                tvGames.setText(ctx.getString(R.string.common_count_fmt,
                        item.gamesToday.longValue()));
            }
            // 帅旗数（activeCountOf 有效 / bannerCountOf 累计）；没查到显占位
            if (item.bannerCount == null) {
                tvBanners.setText(R.string.common_placeholder);
            } else {
                long activeVal = item.bannerActiveCount == null ? 0L : item.bannerActiveCount.longValue();
                // 顺序：有效在前、累计在后（累计≥有效，按日常阅读“数值大的在后”）
                String bannerText = ctx.getString(R.string.account_banner_fmt,
                        activeVal, item.bannerCount.longValue());
                // 有效数高亮：前段「有效」保留本列默认橙色（#E65100），后段「/累计」淡化成灰，
                // 靠明暗对比凸显真正在产日赏的活跃旗数（阁规：日赏只与有效旗挂钩）
                int slash = bannerText.indexOf('/');
                if (slash >= 0) {
                    android.text.SpannableString sp = new android.text.SpannableString(bannerText);
                    sp.setSpan(new android.text.style.ForegroundColorSpan(0xFFBDBDBD),
                            slash, bannerText.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    tvBanners.setText(sp);
                } else {
                    tvBanners.setText(bannerText);
                }
            }
            // 赏功合计：擂台/帅旗/师承/封赏/宗门五类可领之和
            tvRewards.setText(formatToken(item.totalClaimable()));
        }

        /**
         * 每日体力上限（凌烟阁决口径）：{@code 12 + round(√未释放帅旗数 × 0.8)}。
         *
         * <p>依据官方阁规；「未释放帅旗」取当前有效帅旗 {@code activeCountOf}，未回填（null）
         * 按 0、退化为固定 12。与官网名帖显示的体力上限同口径，修掉此前把分母写死 12 导致的
         * 「13/12」误导显示（本号 1 面有效旗 → 12+round(0.8)=13）。</p>
         */
        private static int dailyStaminaCap(BigInteger activeBanners) {
            long active = activeBanners == null ? 0L : Math.max(0L, activeBanners.longValue());
            int bonus = (int) Math.round(Math.sqrt((double) active) * 0.8d);
            return FuntangConfig.ARENA_DAILY_STAMINA + bonus;
        }

        private String formatToken(BigInteger wei) {
            if (wei == null) return "0.00";
            BigDecimal bd = new BigDecimal(wei)
                    .divide(new BigDecimal(BigInteger.TEN.pow(18)), 2, RoundingMode.HALF_UP);
            return bd.toPlainString();
        }

        /** 赏功胶囊全部占位显示（pending/unknown 行不展示半成品数值，但位置先站住） */
        private void placeholderTags() {
            applyPlaceholder(tvTagArena, R.string.account_tag_arena_ph);
            applyPlaceholder(tvTagBanner, R.string.account_tag_banner_ph);
            applyPlaceholder(tvTagLineage, R.string.account_tag_lineage_ph);
            applyPlaceholder(tvTagStipend, R.string.account_tag_stipend_ph);
            applyPlaceholder(tvTagSect, R.string.account_tag_sect_ph);
        }

        /**
         * 绑定赏功五颗金额胶囊（擂台/帅旗/师承/封赏/宗门）：
         * <p>查询没跑完这行时统一占位；查完则按金额分色——可领 &gt;0 绿、=0 灰。</p>
         */
        private void bindTags(AccountStatsItem item, android.content.Context ctx) {
            // 查询没跑完这行：胶囊统一占位，不先把余额单独露出来
            if (!item.tagsReady) {
                placeholderTags();
                return;
            }
            // 擂台（RewardLedger.arenaClaimableOf）
            applyTag(tvTagArena, item.arenaClaimable,
                    ctx.getString(R.string.account_tag_arena_fmt, formatToken(item.arenaClaimable)),
                    R.string.account_tag_arena_ph);
            // 帅旗（views.previewMiningRights）
            applyTag(tvTagBanner, item.mineClaimable,
                    ctx.getString(R.string.account_tag_banner_fmt, formatToken(item.mineClaimable)),
                    R.string.account_tag_banner_ph);
            // 师承（LineageLedger.lineageClaimableOf，窗口未开为 0）
            applyTag(tvTagLineage, item.lineageClaimable,
                    ctx.getString(R.string.account_tag_lineage_fmt, formatToken(item.lineageClaimable)),
                    R.string.account_tag_lineage_ph);
            // 封赏（获旗日窗口开放时的开平方份额 × 单份额度）
            applyTag(tvTagStipend, item.stipendClaimable,
                    ctx.getString(R.string.account_tag_stipend_fmt, formatToken(item.stipendClaimable)),
                    R.string.account_tag_stipend_ph);
            // 宗门（SectLedger.sectClaimableOf）
            applyTag(tvTagSect, item.sectClaimable,
                    ctx.getString(R.string.account_tag_sect_fmt, formatToken(item.sectClaimable)),
                    R.string.account_tag_sect_ph);
        }

        /** 单个金额胶囊：null→占位；否则显文本并按 >0/0 切绿/灰底 */
        private void applyTag(TextView tv, BigInteger wei, String label, int phRes) {
            if (wei == null) {
                applyPlaceholder(tv, phRes);
                return;
            }
            tv.setVisibility(View.VISIBLE);
            tv.setText(label);
            tv.setBackgroundResource(wei.signum() > 0
                    ? R.drawable.bg_tag_green : R.drawable.bg_tag_gray);
        }

        /** 胶囊占位态：灰底显「名称 --」，与真实 0 同色——没查到的不该看起来像有值 */
        private void applyPlaceholder(TextView tv, int phRes) {
            tv.setVisibility(View.VISIBLE);
            tv.setText(phRes);
            tv.setBackgroundResource(R.drawable.bg_tag_gray);
        }
    }

    // endregion

}
