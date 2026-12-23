package com.dt.manager;

import com.dt.model.PayerItem;

import java.util.List;

/**
 * 「按地址录入 + 指定唯一主号」型接收方名单数据层对上层 UI 的最小契约。
 *
 * <p>归集接收方与师傅都是「手工录入地址、维护启用/编号/分组、支持分组折叠 + 拖拽排序 + 启停、
 * 并指定唯一主号（资金去向 / 拜师目标）」的同构名单，八个方法的签名逐字一致，故抽此接口让两个
 * 列表 Activity 复用同一套骨架 {@link com.dt.ui.activity.BaseReceiverListActivity}。</p>
 *
 * <p>接口按「接收方」侧命名——{@link CollectBookManager} 的 address 方法另加一层
 * receiver 转发别名实现本接口；师傅侧（ApprenticeBookManager）同理。</p>
 *
 * <p>注意：主号记录的整对象读取（如 getReceiverMaster）不纳入接口，由该页 Activity 直接调用。</p>
 */
public interface ReceiverBook {

    /** 读全部接收方行，按 sort_order 升序 */
    List<PayerItem> loadReceiverList();

    /** 取主号 id；未设置返回 -1 */
    long getReceiverMasterId();

    /** 只改启用状态 */
    void setReceiverEnabled(long id, boolean enabled);

    /** 拖拽后整体写回排序 */
    void saveReceiverSortOrder(List<Long> ids);

    /** 删除接收方 */
    void deleteReceiver(long id);

    /** 新增接收方（地址校验 + 全局去重；库里无主号时第一条自动成为主号） */
    PayerItem addReceiver(String code, String groupNo, String rawAddress) throws Exception;

    /** 编辑接收方（地址校验 + 全局去重，排除自身） */
    void updateReceiver(long id, String code, String groupNo, String rawAddress) throws Exception;

    /** 指定主号 id（传 -1 取消） */
    void setReceiverMasterId(long id);
}
