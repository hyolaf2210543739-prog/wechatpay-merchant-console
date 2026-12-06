// 回调突发压测：500 QPS × 2min，验证"零丢失 + 落库 P99 ≤ 50ms"（企划书 12.8）
//
// 重要：必须使用**合法签名**的报文，否则压到的是验签拒绝路径（401），
// 测不出落库性能。做法是从历史 notify_log 里取一条报文与其签名头重放。
// 同一去重键会被幂等挡掉——这正是期望行为：压的是"验签 + 解密 + 落库判重"。
import http from 'k6/http';
import { check } from 'k6';
import { Trend, Rate } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const MERCHANT_ID = __ENV.MERCHANT_ID || '1';
const BODY = __ENV.NOTIFY_BODY || '{}';
const SERIAL = __ENV.NOTIFY_SERIAL || '';
const SIGNATURE = __ENV.NOTIFY_SIGNATURE || '';
const TIMESTAMP = __ENV.NOTIFY_TIMESTAMP || '';
const NONCE = __ENV.NOTIFY_NONCE || '';

const ackLatency = new Trend('callback_ack_latency', true);
const lost = new Rate('callback_lost');

export const options = {
  scenarios: {
    callbackFlood: {
      executor: 'constant-arrival-rate',
      rate: 500,
      timeUnit: '1s',
      duration: '2m',
      preAllocatedVUs: 200,
      maxVUs: 800,
    },
  },
  thresholds: {
    // 落库+应答 P99 ≤ 50ms：回调链路只做验签、解密、判重、入队
    'callback_ack_latency': ['p(99)<50'],
    'callback_lost': ['rate==0'],
  },
};

export default function () {
  const res = http.post(`${BASE_URL}/notify/wechat/${MERCHANT_ID}`, BODY, {
    headers: {
      'Content-Type': 'application/json',
      'Wechatpay-Serial': SERIAL,
      'Wechatpay-Signature': SIGNATURE,
      'Wechatpay-Timestamp': TIMESTAMP,
      'Wechatpay-Nonce': NONCE,
    },
    tags: { name: 'callback' },
  });
  ackLatency.add(res.timings.duration);
  // 微信只认 2xx + 200 才是"已收到"；非 2xx 意味着渠道会重试 = 我们丢了应答
  const accepted = check(res, { 'ack is 200': (r) => r.status === 200 });
  lost.add(!accepted);
}
