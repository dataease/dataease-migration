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
    args = parser.parse_args()

    # Direct child only. The parent and dependency versions are independent.
    version = ET.parse(ROOT / "pom.xml").findtext("{http://maven.apache.org/POM/4.0.0}version", "").strip()
    if not re.fullmatch(NUMBER, version):
        sys.exit("pom.xml 项目版本应为 major.minor 或 major.minor.patch")
    if args.tag is not None:
        if not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}", args.tag):
            sys.exit("镜像标签无效")
        release = re.match(r"^[vV]?([0-9]+(?:\.[0-9]+)+)(?:$|[-_])", args.tag)
        if release and release[1] != version:
            sys.exit(f"镜像标签 {args.tag} 与项目版本 {version} 不一致")
        if args.tag == "latest":
            sys.exit("请使用项目版本标签并勾选同步更新 latest")
    if args.latest and args.tag not in (version, "v" + version):
        sys.exit(f"仅正式版本 v{version} 可同时更新主版本和 latest")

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
