// 长稳测试：50 QPS × 24h，验证无内存泄漏、GC 正常（企划书 12.8）
// 关注点不是延迟峰值，而是"跑满一天后堆内存是否回到基线"。
import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const TOKEN = __ENV.TOKEN || '';

export const options = {
  scenarios: {
    soak: {
      executor: 'constant-arrival-rate',
      rate: 50,
      timeUnit: '1s',
      duration: '24h',
      preAllocatedVUs: 50,
      maxVUs: 150,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.005'],
    http_req_duration: ['p(95)<300', 'p(99)<600'],
  },
};

export default function () {
  const headers = { Authorization: `Bearer ${TOKEN}`, Accept: 'application/json' };
  const res = http.get(`${BASE_URL}/api/v1/orders?limit=20`, { headers, tags: { name: 'soak-orders' } });
  check(res, { 'status is 200': (r) => r.status === 200 });
}
