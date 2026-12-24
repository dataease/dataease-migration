"""Sync/check release references without building or publishing any artifacts."""
import argparse
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
NUMBER = r"[0-9]+\.[0-9]+(?:\.[0-9]+)?"
IMAGE = r"(?<=/dataease/dataease-migration:v)" + NUMBER + r'(?=[}"\s]|$)'
JAR = r"(?<=dataease-migration-)" + NUMBER + r"(?=\.jar\b)"
REFERENCES = {
    "Dockerfile": [r"(?m)(?<=^ARG APP_VERSION=)" + NUMBER + r"$"],
    "docker-compose.yml": [IMAGE],
    "docker-compose.remote.yml": [IMAGE],
    "README.md": [IMAGE, JAR],
    "docs/installation.md": [JAR],
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sync", action="store_true", help="update references from pom.xml")
    parser.add_argument("--tag", help="check the requested Docker tag")
    parser.add_argument("--latest", action="store_true", help="require a stable release tag")
    parser.add_argument("--platforms", help="comma-separated build platforms")
    args = parser.parse_args()

    # Direct child only. The parent and dependency versions are independent.
    version = ET.parse(ROOT / "pom.xml").findtext("{http://maven.apache.org/POM/4.0.0}version", "").strip()
    if not re.fullmatch(NUMBER, version):
        sys.exit("pom.xml 项目版本应为 major.minor 或 major.minor.patch")
    if args.tag is not None:
        if not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}", args.tag):
            sys.exit("镜像标签无效")
        tag = args.tag
        if tag.lower() == "latest" or re.fullmatch(r"[vV]?[0-9]+", tag):
            sys.exit("主版本和 latest 标签由正式版本自动生成，请勿直接指定")
        if re.match(r"^[vV][0-9]|^[0-9]+[._-]", tag):
            release = re.fullmatch(rf"[vV]?({NUMBER})(?:[-_][A-Za-z0-9][A-Za-z0-9_.-]*)?", tag)
            if not release or release[1] != version:
                sys.exit(f"镜像标签应与项目版本 {version} 一致，预发布版本请使用 v{version}-rc.1 格式")
    stable_tag = "v" + version
    if args.latest and args.tag != stable_tag:
        sys.exit(f"仅正式版本 {stable_tag} 可同时更新主版本和 latest")
    if args.tag and re.fullmatch(rf"[vV]?{NUMBER}", args.tag):
        if args.tag != stable_tag:
            sys.exit(f"正式镜像标签必须为 {stable_tag}，与 Compose 默认镜像一致")
        if sorted((args.platforms or "").split(",")) != ["linux/amd64", "linux/arm64"]:
            sys.exit("正式镜像必须同时构建 linux/amd64 和 linux/arm64，单架构测试请使用预发布标签")

    changes = {}
    for name, patterns in REFERENCES.items():
        path = ROOT / name
        original = text = path.read_text(encoding="utf-8")
        for pattern in patterns:
            text, count = re.subn(pattern, version, text)
            if not count:
                sys.exit(f"{name} 未找到预期的版本引用，请检查文件格式")
        if text != original:
            changes[path] = text
    if changes and not args.sync:
        files = ", ".join(p.name for p in changes)
        sys.exit(f"{files} 与 pom.xml 版本不一致，请执行 python3 docker/version.py --sync")
    for path, text in changes.items():
        path.write_text(text, encoding="utf-8")
    print(version)


if __name__ == "__main__":
    main()
