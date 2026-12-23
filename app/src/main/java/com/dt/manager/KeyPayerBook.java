package com.dt.manager;

import com.dt.model.PayerItem;

import java.util.List;

/**
 * 「引用型支付方名单」数据层对上层 UI 的最小契约（对标 wlClient 阶段3：合并归集/盟主令支付方管理页）。
 *
 * <p>归集支付方与门徒都是「从私钥管理导入引用、只存 key_id + 展示快照」的同构名单，
 * 六个支付方方法的签名逐字一致，故抽此接口让列表 Activity 复用同一套骨架
 * {@link com.dt.ui.activity.BaseKeyPayerListActivity}。
 * {@link CollectBookManager}（以及后续 ApprenticeBookManager）各自实现。</p>
 *
 * <p>注意：这里只覆盖名单真正共有的支付方侧操作；导入判重用的
 * {@code collectPayerKeyExists}/{@code apprenticeKeyExists} 命名不同，不纳入接口，
 * 由各自 Activity 通过模板方法提供。</p>
 */
public interface KeyPayerBook {

    /** 读全部引用行，按 sort_order 升序（归集为 CollectPayerItem，门徒为 ApprenticeItem） */
    List<? extends PayerItem> loadPayerList();

    /** 从私钥管理批量导入引用，返回实际导入条数 */
    int importFromKeys(List<KeyStoreManager.KeyEntry> keys);

    /** 只改启用状态 */
    void setPayerEnabled(long id, boolean enabled);

    /** 只改编号与分组 */
    void updatePayerMeta(long id, String code, String groupNo);

    /** 删除引用（不动私钥管理原记录） */
    void deletePayer(long id);

    /** 拖拽后整体写回排序 */
    void savePayerSortOrder(List<Long> ids);
}
