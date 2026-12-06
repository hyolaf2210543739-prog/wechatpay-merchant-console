#!/usr/bin/env python3
"""用 MySQL 方言语法树校验仓库里的 SQL 文件。

为什么需要它：本项目的 DDL 只在 Flyway（生产 MySQL 8）上执行，而开发机没有 MySQL。
CI 里如果没有 MySQL 服务，就很容易"改错一个逗号，部署时才炸"。这个脚本用
sqlglot 的 MySQL 解析器做**语法级**校验（不做语义/权限/索引名长度校验）。

用法：python3 scripts/validate-sql.py [目录/文件 ...]
退出码：0 全部可解析；1 存在解析失败。
"""
import sys
import pathlib
import sqlglot
from sqlglot.errors import ParseError

DEFAULT_TARGETS = [
    "server/pay-adapter-persistence/src/main/resources/db/migration",
    "deploy/mysql/init",
    "deploy/mysql/grants",
]

def statements(text):
    """按分号切分；忽略纯注释块。sqlglot 可直接解析多语句字符串。"""
    return text

def main(argv):
    targets = argv[1:] or DEFAULT_TARGETS
    files = []
    for target in targets:
        path = pathlib.Path(target)
        if path.is_dir():
            files.extend(sorted(path.rglob("*.sql")))
        elif path.exists():
            files.append(path)
        else:
            print(f"[WARN] 目标不存在：{target}")
    if not files:
        print("没有找到 SQL 文件")
        return 0

    failed = 0
    for file in files:
        text = file.read_text(encoding="utf-8")
        try:
            # MySQL 方言；部分语句（CREATE DATABASE 选项、GRANT）由 sqlglot 尽力解析
            sqlglot.parse(text, read="mysql")
            print(f"  [OK]   {file}")
        except ParseError as exc:
            failed += 1
            print(f"  [FAIL] {file}: {exc}")
    print(f"\n共 {len(files)} 个 SQL 文件，失败 {failed} 个")
    return 1 if failed else 0

if __name__ == "__main__":
    sys.exit(main(sys.argv))
