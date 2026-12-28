"""Read-only GitHub configuration checks for publishing or standalone recovery."""
import argparse
import json
import re
import subprocess
import sys

from release_gate import SUITES

REPO = re.compile(r"[\w.-]+/[\w.-]+", re.ASCII)
REGRESSION = "operations-regression"


def github(path, query="."):
    try:
        output = subprocess.run(["gh", "api", "--method", "GET", path, "--jq", query],
                                capture_output=True, timeout=30, check=True)
        return json.loads(output.stdout)
    except (OSError, subprocess.SubprocessError, ValueError):
        raise RuntimeError("无法读取 GitHub 配置，请检查 gh 登录状态、网络和仓库读取权限。") from None


def restricted(environment, path, branch):
    policy = environment.get("deployment_branch_policy") or {}
    if not policy.get("custom_branch_policies"):
        return False
    result = github(path + "/deployment-branch-policies?per_page=100")
    rules = result["branch_policies"]
    return (len(rules) == result["total_count"] == 1 and rules[0].get("type") == "branch"
            and rules[0].get("name") == branch)


def check_regression(path, repo, errors):
    variables = github(path + "/variables?per_page=100",
                       '[.variables[] | select(.name=="OPERATIONS_QA_REPOSITORY" or '
                       '.name=="OPERATIONS_QA_REVISION") | {key:.name,value:.value}] | from_entries')
    secrets = github(path + "/secrets?per_page=100", "[.secrets[].name]")
    if "OPERATIONS_QA_READ" not in secrets:
        errors.append("缺少环境密钥 OPERATIONS_QA_READ。")
    qa, rev = (variables.get(name, "") for name in ("OPERATIONS_QA_REPOSITORY", "OPERATIONS_QA_REVISION"))
    valid_repo = REPO.fullmatch(qa) and qa.lower() != repo.lower() and not set(qa.split("/")) & {".", ".."}
    valid_rev = re.fullmatch("[0-9a-f]{40}", rev)
    if not valid_repo:
        errors.append("OPERATIONS_QA_REPOSITORY 需指定独立的私有回归仓库。")
    if not valid_rev:
        errors.append("OPERATIONS_QA_REVISION 需固定到已审核的 40 位提交号。")
    if not valid_repo or not valid_rev:
        return
    if github("repos/" + qa, ".private") is not True:
        errors.append("回归仓库必须是私有仓库。")
        return
    if github(f"repos/{qa}/commits/{rev}", "{sha: .sha}")["sha"] != rev:
        errors.append("回归仓库的实际提交号与配置不符。")
        return
    tree = github(f"repos/{qa}/git/trees/{rev}?recursive=1")
    if tree.get("truncated"):
        errors.append("无法完整核对回归仓库目录。")
        return
    paths = {entry["path"] for entry in tree["tree"] if entry["mode"] in ("100644", "100755")}
    for suite in SUITES:
        if "src/test/java/com/dataease/migration/operations/" + suite.replace(".", "/") + ".java" not in paths:
            errors.append(f"回归仓库的指定提交缺少 {suite}。")


def check(repo, recovery=False):
    errors = []
    if not recovery:
        names = github(f"repos/{repo}/actions/secrets?per_page=100", "[.secrets[].name]")
        if "ALIYUN_REGISTRY_HOST" not in names:
            errors.append("缺少镜像仓库地址 ALIYUN_REGISTRY_HOST。")
        if "ALIYUN_REGISTRY_USERNAME" not in names:
            errors.append("缺少镜像仓库用户名 ALIYUN_REGISTRY_USERNAME。")
        if "ALIYUN_REGISTRY_PASSWORD" not in names:
            errors.append("缺少镜像仓库密码 ALIYUN_REGISTRY_PASSWORD。")
        return errors

    base = f"repos/{repo}/environments"
    result = github(base + "?per_page=100")
    if not any(item["name"] == REGRESSION for item in result["environments"]):
        return [f"缺少 {REGRESSION} 环境。"]
    path = base + "/" + REGRESSION
    if not restricted(github(path), path, "dev"):
        errors.append(f"{REGRESSION} 需仅允许 dev 分支。")
    check_regression(path, repo, errors)
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", default="dataease/dataease-migration")
    parser.add_argument("--recovery", action="store_true", help="仅检查独立恢复回归的环境和私有套件")
    args = parser.parse_args()
    if not REPO.fullmatch(args.repo) or set(args.repo.split("/")) & {".", ".."}:
        parser.error("仓库名应为 owner/repo")
    errors = check(args.repo, args.recovery)
    if errors:
        for error in errors:
            print("未通过  " + error, file=sys.stderr)
        sys.exit(1)
    if args.recovery:
        print("已核对独立恢复回归环境、分支限制、密钥名称和套件路径。")
    else:
        print("已核对三个镜像推送密钥的名称，未测试登录或推送。")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, TypeError, KeyError, ValueError, AttributeError):
        sys.exit("无法完整核对 GitHub 配置，请检查 gh 登录状态、网络和权限。")
