// 订单查询压测：目标 P99 ≤ 200ms、错误率 < 0.1%（企划书 12.8）
// 为什么先跑这个：80% 的小程序流量集中在"首页/列表/查询"三个接口，
// 它们的延迟决定用户对"系统快不快"的全部印象。
import http from 'k6/http';
import { check } from 'k6';
import { Trend, Rate } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:8080';
const TOKEN = __ENV.TOKEN || '';

const queryLatency = new Trend('order_query_latency', true);
const queryErrors = new Rate('order_query_errors');

export const options = {
  scenarios: {
    orderQuery: {
      executor: 'constant-arrival-rate',
      rate: 200,
      timeUnit: '1s',
      duration: '10m',
      preAllocatedVUs: 200,
      maxVUs: 600,
    },
  },
  thresholds: {
    'order_query_latency': ['p(99)<200'],
    'order_query_errors': ['rate<0.001'],
    'http_req_failed': ['rate<0.001'],
  },
};

const headers = {
  Authorization: `Bearer ${TOKEN}`,
  Accept: 'application/json',
};

export default function () {
  const res = http.get(`${BASE_URL}/api/v1/orders?limit=20`, { headers, tags: { name: 'orders' } });
  queryLatency.add(res.timings.duration);
  const ok = check(res, {
    'status is 200': (r) => r.status === 200,
    'envelope ok': (r) => {
      try {
        return JSON.parse(r.body).code === '0';
      } catch (e) {
        return false;
      }
    },
  });
  queryErrors.add(!ok);
}
