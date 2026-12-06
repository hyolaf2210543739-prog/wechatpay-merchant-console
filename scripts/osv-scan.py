#!/usr/bin/env python3
"""依赖漏洞扫描（OSV.dev 查询，无需安装 Trivy/SCA 商业工具）。

思路：从 Maven 解析出的依赖清单里取出 (group, artifact, version)，
批量询问 OSV.dev（Google 维护的开源漏洞库），按 CVSS/severity 归类输出。
CI 里可在没有 Docker / 没有 Trivy 的环境下跑（只要有网络）。

用法：
    cd server && mvn -q dependency:list -DoutputFile=/tmp/deps.txt
    python3 scripts/osv-scan.py /tmp/deps.txt
退出码：0 无 HIGH/CRITICAL；1 存在 HIGH/CRITICAL 漏洞。
"""
import json
import pathlib
import re
import sys
import urllib.request

ALLOWLIST_FILE = pathlib.Path("security/osv-allowlist.txt")


def load_allowlist():
    """读取允许清单：每行 `<ID>  # 理由`。缺失时返回空集合。"""
    if not ALLOWLIST_FILE.exists():
        return {}
    allowed = {}
    for line in ALLOWLIST_FILE.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        vuln_id, _, reason = line.partition("#")
        vuln_id = vuln_id.strip()
        if vuln_id:
            allowed[vuln_id] = reason.strip()
    return allowed

OSV_BATCH = "https://api.osv.dev/v1/querybatch"
OSV_VULN = "https://api.osv.dev/v1/vulns/"

LINE = re.compile(r"^\s+([\w.\-]+):([\w.\-]+):(?:jar|pom|war):([\w.\-]+):(compile|runtime|provided)")


def parse(deps_file):
    coords = []
    for line in open(deps_file, encoding="utf-8"):
        m = LINE.match(line)
        if m:
            coords.append((m.group(1), m.group(2), m.group(3), m.group(4)))
    return coords


def query_batch(coords):
    payload = {"queries": []}
    for group, artifact, version, _ in coords:
        name = f"{group}:{artifact}"
        payload["queries"].append({"package": {"name": name, "ecosystem": "Maven"}, "version": version})
    request = urllib.request.Request(
        OSV_BATCH,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(request, timeout=120) as response:
        return json.loads(response.read().decode("utf-8"))["results"]


def fetch_vuln(vuln_id):
    with urllib.request.urlopen(OSV_VULN + vuln_id, timeout=60) as response:
        return json.loads(response.read().decode("utf-8"))


def severity_of(vuln):
    for entry in vuln.get("severity", []) or []:
        score = entry.get("score", "")
        if "/" in score:  # CVSS vector
            continue
        try:
            value = float(score)
        except ValueError:
            continue
        if value >= 9.0:
            return "CRITICAL", value
        if value >= 7.0:
            return "HIGH", value
        if value >= 4.0:
            return "MEDIUM", value
        return "LOW", value
    # 无 severity 字段时按数据库来源的生态严重度粗略判定
    db = (vuln.get("database_specific") or {}).get("severity", "")
    mapping = {"CRITICAL": "CRITICAL", "HIGH": "HIGH", "MODERATE": "MEDIUM", "LOW": "LOW"}
    return mapping.get(str(db).upper(), "UNKNOWN"), None


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    coords = parse(argv[1])
    print(f"依赖条目：{len(coords)}（仅 compile/runtime/provided）")
    results = query_batch(coords)
    findings = []
    for (group, artifact, version, scope), result in zip(coords, results):
        for vuln in result.get("vulns", []) or []:
            findings.append((group, artifact, version, scope, vuln["id"]))

    print(f"命中漏洞条目：{len(findings)}")
    if not findings:
        print("结论：通过（未发现已知漏洞）")
        return 0

    allowlist = load_allowlist()
    cache = {}
    worst = 0
    rows = []
    for group, artifact, version, scope, vuln_id in findings:
        vuln = cache.get(vuln_id) or fetch_vuln(vuln_id)
        cache[vuln_id] = vuln
        severity, score = severity_of(vuln)
        summary = (vuln.get("summary") or "").strip()[:110]
        if vuln_id in allowlist:
            # 不阻断，但仍打印（带理由），避免"允许了就等于忘了"
            rows.append(("ALLOWED", group, artifact, version, vuln_id, score,
                         f"{summary} — 允许理由: {allowlist[vuln_id]}"))
            continue
        rows.append((severity, group, artifact, version, vuln_id, score, summary))
        worst = max(worst, {"CRITICAL": 4, "HIGH": 3, "MEDIUM": 2, "LOW": 1}.get(severity, 0))

    order = {"CRITICAL": 0, "HIGH": 1, "MEDIUM": 2, "LOW": 3, "UNKNOWN": 4, "ALLOWED": 9}
    rows.sort(key=lambda r: (order.get(r[0], 9), r[1], r[2]))
    print(f"\n{'LEVEL':9} {'ARTIFACT':45} {'VERSION':14} ID / SUMMARY")
    for severity, group, artifact, version, vuln_id, score, summary in rows:
        print(f"{severity:9} {(group + ':' + artifact)[:45]:45} {version:14} {vuln_id}"
              + (f" (score {score})" if score else ""))
        print(f"{'':9}   {summary}")
    blocking = [r for r in rows if r[0] in ("CRITICAL", "HIGH")]
    print(f"\n结论：{'不通过' if blocking else '通过'}（CRITICAL/HIGH = {len(blocking)}）")
    return 1 if blocking else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
