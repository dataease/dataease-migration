"""Verify the OCI candidate or the reports of a standalone recovery run."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import tarfile
import xml.etree.ElementTree as ET

SUITES = {
    "app.OperationsRecoveryIT": 29,
    "exec.AutomationReadbackIT": 9,
    "app.ReleaseRecoveryIT": 52,
}


def require(ok, reason):
    if not ok:
        sys.exit(reason)


def check_suites(directory):
    total = 0
    for suite, minimum in SUITES.items():
        name = "com.dataease.migration.operations." + suite
        report = directory / ("TEST-" + name + ".xml")
        require(report.is_file(), f"缺少 {suite} 回归报告")
        root = ET.parse(report).getroot()
        cases = root.findall("testcase")
        require(root.get("name") == name and len(cases) == int(root.get("tests", "-1"))
                and len({case.get("name") for case in cases}) >= minimum
                and all(case.get("classname") == name and case.get("name") for case in cases),
                f"{suite} 用例不全，至少需要 {minimum} 项")
        for status in ("failures", "errors", "skipped"):
            require(root.get(status) == "0", f"{suite} 含 {status}")
        require(not any(root.find(".//" + tag) is not None
                        for tag in ("failure", "error", "skipped", "flakyFailure", "flakyError")),
                f"{suite} 存在失败、重试或跳过")
        total += len(cases)
    print(f"核心恢复回归通过 {total} 项")


def check_image(path, digest):
    # Buildx exports a single, multi-platform image index inside the OCI layout.
    with tarfile.open(path, "r:") as archive:
        def read(name):
            item = archive.getmember(name)
            require(item.isfile() and item.size < 1024 * 1024, "候选镜像索引无效")
            return archive.extractfile(item).read()

        roots = json.loads(read("index.json"))["manifests"]
        require(len(roots) == 1 and roots[0]["digest"] == digest, "候选镜像摘要与构建记录不一致")
        index = read("blobs/sha256/" + digest.split(":")[1])
        require("sha256:" + hashlib.sha256(index).hexdigest() == digest, "镜像索引内容与摘要不一致")
        platforms = [entry["platform"] for entry in json.loads(index)["manifests"]]
        require(sorted(p["os"] + "/" + p["architecture"] for p in platforms)
                == ["linux/amd64", "linux/arm64"], "候选镜像必须包含 AMD64 和 ARM64")
    print("已核对双架构候选镜像", digest)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--reports", type=Path)
    group.add_argument("--image", type=Path)
    parser.add_argument("--digest")
    args = parser.parse_args()
    if args.reports:
        check_suites(args.reports)
        return
    require(re.fullmatch("sha256:[0-9a-f]{64}", args.digest or ""), "缺少候选镜像摘要")
    check_image(args.image, args.digest)


if __name__ == "__main__":
    main()
