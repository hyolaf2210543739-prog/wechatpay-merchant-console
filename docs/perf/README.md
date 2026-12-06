# 性能实测报告（占位）

**当前状态：没有任何实测数据。** 本目录用于归档每次大版本发布前的压测结果（企划书 12.8：
"每次大版本发布前必跑，结果归档 `docs/perf/`"）。

## 归档规范

```
docs/perf/YYYY-MM-DD/
├── meta.md          # 环境（机型/档位/数据量）、版本号、压测脚本参数
├── order-query.json # k6 --summary-export 原始结果
├── order-create.json
├── callback-flood.json
├── soak.json
└── conclusion.md    # 是否达标、瓶颈定位、结论与后续动作
```

## 为什么现在还是空的（诚实说明）

开发机没有可用的压测环境：无 Docker、无独立 MySQL/Redis、无真实微信商户号与已备案域名。
因此 `docs/performance.md` 中所有 SLO 均为**设计目标**，不是实测值。
在具备部署环境的机器上按 `scripts/loadtest/README.md` 执行后，把结果补到这里即可。
