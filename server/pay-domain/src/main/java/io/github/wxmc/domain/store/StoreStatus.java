package io.github.wxmc.domain.store;

/**
 * 门店状态（{@code store.status}）。
 *
 * <p><b>为什么只有"可用/停用"，没有"删除"</b>：门店是订单与报表的归属维度
 * （企划书 7.1 的 {@code sys_data_scope}、13.7 的"门店业绩按订单归属门店统计"）。
 * 一旦有任何历史订单引用过它，物理删除就会让 {@code payment_order.store_id}
 * 指向不存在的门店——报表按门店下钻时断链，而"补回一行"比重建一个门店贵得多。
 * 因此"关掉一家店"的语义是 {@link #DISABLED}：新单不收，历史单照常查、照常退。</p>
 */
public enum StoreStatus {

    /** 正常营业：可以下单，是门店的初始状态。 */
    ACTIVE,

    /** 已停用：不再接收新订单，但历史订单的查询/退款/对账一概不受影响。 */
    DISABLED;

    /** 是否允许在该门店下新单（停用只收口"新单"，不追溯历史，见类注释）。 */
    public boolean canAcceptOrder() {
        return this == ACTIVE;
    }
}
