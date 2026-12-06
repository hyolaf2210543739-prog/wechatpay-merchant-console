package io.github.wxmc.domain.channel;

import io.github.wxmc.domain.reconcile.BillType;
import java.time.LocalDate;

/**
 * 账单下载请求。
 */
public record BillQuery(ChannelContext context, BillType billType, LocalDate billDate) {
}
