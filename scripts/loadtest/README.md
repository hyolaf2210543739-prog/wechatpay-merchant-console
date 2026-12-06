# 压测脚本（k6）

> **状态：脚本已就绪，尚未在真实环境执行。** 本仓库当前所有 SLO 均为设计目标，
> 未生成 `docs/perf/` 下的实测报告——这一点在 `docs/performance.md` 里也是如实标注的。

对应企划书 12.8「压测方案」的四个场景 + 一个长稳场景：

| 脚本 | 场景 | 负载 | 通过标准（企划书 12.8） |
|---|---|---|---|
| `order-query.js` | 订单查询（最高频读） | 200 QPS × 10min | P99 ≤ 200ms，错误率 < 0.1% |
| `order-create.js` | 下单（含渠道往返，需真实/沙箱商户） | 100 QPS × 10min | P99 ≤ 800ms |
| `callback-flood.js` | 回调突发 | 500 QPS × 2min | 零丢失，落库 P99 ≤ 50ms |
| `reconcile-1m.js` | 对账 100 万行 | 单批 | ≤ 30min，内存 < 2GB |
| `soak.js` | 长稳 | 50 QPS × 24h | 无内存泄漏，GC 正常 |

## 运行前置

1. 服务端已按 `docs/deployment.md` 部署，且已完成器初始化（管理员登录 + 绑定 MFA）。
2. 导出**只读**查询令牌（压测不要用超级管理员，避免审计被压测噪音淹没）：

```bash
export WXMC_BASE_URL=https://console.example.com
export WXMC_TOKEN="<管理端访问令牌>"
```

3. 安装 k6：`brew install k6` / `docker run --rm -i grafana/k6 run -`。

## 执行

```bash
# 读接口基线（最常用，先跑这个）
k6 run -e BASE_URL=$WXMC_BASE_URL -e TOKEN=$WXMC_TOKEN scripts/loadtest/order-query.js

# 结果归档（CI/发版前必做）
mkdir -p docs/perf/$(date +%F)
k6 run --summary-export=docs/perf/$(date +%F)/order-query.json \
  -e BASE_URL=$WXMC_BASE_URL -e TOKEN=$WXMC_TOKEN scripts/loadtest/order-query.js
```

## 注意事项（踩过的坑）

- **别用生产商户压测下单**：会真实产生支付单与回调，污染对账数据。用沙箱或独立测试库。
- 回调压测必须**构造合法签名**（否则全部 401，压的是限流而不是落库路径）；
  建议直接从 `notify_log` 里取一条历史报文的签名头重放（同一 out_trade_no 会被幂等挡掉，
  这正是期望行为——压测要压的是"验签+落库"的 CPU 与 IO，不是业务写入）。
- 压测期间把 `wxmc.jobs.enabled` 设为 `false`，避免定时任务干扰延迟统计。
- 观察 Grafana 资损看板的同时，看 `wxmc_callback_pending_count` 是否堆积。
