#!/usr/bin/env python3
"""审核 #28：libcore/go.mod 与上游 sing-box go.mod 对齐检查。

libcore 的依赖是独立 pin 的（sing-box 本体走 replace 指向上游
检出）。Go MVS 取两者要求的最大值：libcore pin 比上游旧会被
上游顶掉、不致命；比上游新则等于未经上游验证的版本进包。
两种漂移都应是有意为之，故共同依赖版本不一致即失败，逼一次
显式同步。libcore 独有（x/mobile、ulikunitz/xz、sing-box 占位）
与上游独有（桌面端依赖等）不查。

用法：check_go_mod_alignment.py <sing-box检出目录>
CI 的 gotest 作业在 get_source 后运行；本地升核心时手动跑。
"""

import re
import sys
from pathlib import Path


def requires(path: Path) -> dict[str, str]:
    deps = {}
    for line in path.read_text().splitlines():
        match = re.match(r"\s*([\w./-]+)\s+(v\S+)", line)
        if match and "." in match.group(1):
            deps[match.group(1)] = match.group(2)
    return deps


def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    repo_root = Path(__file__).resolve().parents[3]
    libcore = requires(repo_root / "libcore/go.mod")
    upstream = requires(Path(sys.argv[1]) / "go.mod")
    drift = [
        f"{name}: libcore {libcore[name]} != upstream {upstream[name]}"
        for name in sorted(set(libcore) & set(upstream))
        if libcore[name] != upstream[name]
    ]
    if drift:
        print("go.mod 依赖漂移（同步 libcore/go.mod 后再构建）:")
        print("\n".join(drift))
        return 1
    common = len(set(libcore) & set(upstream))
    print(f"go.mod alignment OK: {common} common deps match upstream")
    return 0


if __name__ == "__main__":
    sys.exit(main())
