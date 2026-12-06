// 下单压测：100 QPS × 10min，P99 ≤ 800ms（含微信 API 往返，企划书 12.8）
//
// 前置：需要一个可用商户（已导入证书与 APIv3 密钥），并建议使用沙箱/测试库，
// 否则会真实产生支付单与回调，污染对账数据。
import http from 'k6/http';
import { check } from 'k6';
import { Trend, Rate } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const TOKEN = __ENV.TOKEN || '';
const MERCHANT_ID = Number(__ENV.MERCHANT_ID || '1');
const STORE_ID = __ENV.STORE_ID ? Number(__ENV.STORE_ID) : null;
const OPENID = __ENV.PAYER_OPENID || '';

const createLatency = new Trend('order_create_latency', true);
const createErrors = new Rate('order_create_errors');

export const options = {
  scenarios: {
    orderCreate: {
      executor: 'constant-arrival-rate',
      rate: 100,
      timeUnit: '1s',
      duration: '10m',
      preAllocatedVUs: 100,
      maxVUs: 400,
    },
  },
  thresholds: {
    'order_create_latency': ['p(99)<800'],
    'order_create_errors': ['rate<0.001'],
  },
};

export default function () {
  const payload = JSON.stringify({
    merchantId: MERCHANT_ID,
    storeId: STORE_ID,
    amountCents: 1,
    payMethod: 'JSAPI',
    description: 'k6 压测订单',
    payerOpenId: OPENID,
  });
  const res = http.post(`${BASE_URL}/api/v1/orders`, payload, {
    headers: {
      Authorization: `Bearer ${TOKEN}`,
      'Content-Type': 'application/json',
      // 每个请求独立幂等键，避免被 24h 幂等缓存吃掉（否则压不出真实路径）
      'Idempotency-Key': `k6-${__VU}-${__ITER}-${Date.now()}`,
    },
    tags: { name: 'createOrder' },
  });
  createLatency.add(res.timings.duration);
  const ok = check(res, { 'status is 200': (r) => r.status === 200 });
  createErrors.add(!ok);
}
