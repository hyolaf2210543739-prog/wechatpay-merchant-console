package io.github.wxmc.application.dto;

import java.util.Map;

/**
 * 小程序下单结果：前端拿到就能调 {@code wx.requestPayment}。
 *
 * <p>{@code payParams} 已按小程序 SDK 要求拼好（timeStamp/nonceStr/package/signType/paySign），
 * 前端不做任何签名计算——前端计算签名等于把私钥逻辑暴露出去（企划书 11.9）。</p>
 */
public record MpPrepayResult(String outTradeNo, Map<String, String> payParams, String status, long expireAtEpochSecond) {
}
