package io.github.wxmc.application.dto;

import io.github.wxmc.domain.merchant.MerchantType;

/**
 * 新增商户命令。
 */
public record CreateMerchantCommand(
    String merchantNo,
    String merchantName,
    MerchantType merchantType,
    Long parentMerchantId,
    String appId,
    String subAppId,
    int feeRateBp,
    String contactName
) {
}
