#!/bin/bash
set -euo pipefail

script=$(readlink -f -- "$0")
root=$(cd -- "$(dirname -- "$script")/.." && pwd -P)
cd -- "$root"
native=false
if [[ "$script" == "$root/.ops-runtime/dectl" && -f .ops-runtime/native-project && ! -L .ops-runtime/native-project ]]; then
    native=true
    [[ "${1:-}" != uninstall ]] || { echo "原厂安装请使用原厂卸载流程。" >&2; exit 1; }
else
    [[ -d .ops-install-claim && ! -L .ops-install-claim ]]
fi
community=false
if [[ "${1:-}" == uninstall && "${2:-}" == --community ]]; then
    [[ "$(dirname -- "$script")" == "$root/.ops-install-claim" && ! -L .env && ! -L docker-compose.yml ]]
    grep -qx 'DE_INSTALL_MODE=community' .env
    project=${3:-}
    [[ "$project" =~ ^deops-([a-f0-9]{8}-[a-f0-9]{3}|(extra|v3)-[a-f0-9]{12})$ ]]
    community=true
elif [[ "$native" == true ]]; then
    project=$(cat .ops-runtime/native-project)
else
    [[ -f .ops-runtime/compose-project ]]
    project=$(cat .ops-runtime/compose-project)
    if grep -qx 'DE_INSTALL_MODE=community' .env; then
        [[ "$project" =~ ^deops-([a-f0-9]{8}-[a-f0-9]{3}|(extra|v3)-[a-f0-9]{12})$ && "${1:-}" != uninstall ]] || exit 1
        community=true
    fi
fi
[[ "$project" =~ ^[a-z0-9][a-z0-9_-]*$ ]]
network="deops_$project"

compose() {
    local -a engine args
    if docker compose version >/dev/null 2>&1; then
        engine=(docker compose)
    else
        engine=(docker-compose)
    fi
    if [[ "$community" == true ]]; then
        args=(-p "$project" -f docker-compose.yml)
        if grep -qx 'DE_OPS_VENDOR_COMMUNITY=true' .env && ! grep -Eq '^DE_EXTERNAL_(MYSQL|DB)=true$' .env; then
            args+=(-f docker-compose-mysql.yml)
        fi
        if [[ -f .ops-compose-release.yml ]] && grep -qx 'DE_OPS_VENDOR_COMMUNITY=true' .env; then
            args+=(-f .ops-compose-release.yml)
        fi
        if [[ -f .ops-compose-guard.yml ]]; then args+=(-f .ops-compose-guard.yml); fi
        "${engine[@]}" "${args[@]}" "$@"
        return
    fi
    args=(-p "$project" -f docker-compose.yml)
    if ! grep -Eq "^DE_EXTERNAL_(MYSQL|DB)=('true'|true)$" .env; then args+=(-f docker-compose-mysql.yml); fi
    args+=(-f docker-compose-apisix.yml -f docker-compose-task.yml -f docker-compose-playwright.yml)
    if [[ -f .ops-compose-instance.yml ]]; then args+=(-f .ops-compose-instance.yml); fi
    if [[ -f .ops-compose-release.yml ]]; then args+=(-f .ops-compose-release.yml); fi
    if [[ -f .ops-compose-guard.yml ]]; then args+=(-f .ops-compose-guard.yml); fi
    "${engine[@]}" "${args[@]}" "$@"
}

verify_project() {
    local ids id working_dir
    ids=$(docker ps -aq --filter "label=com.docker.compose.project=$project")
    for id in $ids; do
        working_dir=$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$id")
        if [[ "$working_dir" != "$root" ]]; then
            printf 'Compose 项目包含其他目录的容器，已停止操作。\n' >&2
            return 1
        fi
    done
}

project_containers() {
    docker ps -aq --no-trunc --filter "label=com.docker.compose.project=$project"
}

# The vendor unit follows the primary dectl link, including after a V2 -> V3 switch.
# Never install a unit supplied by an unrecognised package or replace an existing one.
unit=/etc/systemd/system/dataease.service
owns_boot_service() {
    [[ -L /usr/local/bin/dectl && "$(readlink -- /usr/local/bin/dectl)" == "$root/bin/dectl" &&
       -f "$unit" && ! -L "$unit" &&
       "$(sha256sum -- "$unit" | cut -d' ' -f1)" == b349f8632fad28eda33f1b18f25941cbaebaa1393e65fbb746f868be8cc92e87 ]]
}

enable_boot_service() (
    local template=bin/dataease/dataease.service tmp
    [[ "$native" == false && "$script" == "$root/bin/dectl" && "$(readlink -- /usr/local/bin/dectl)" == "$script" ]]
    if [[ ! -d /run/systemd/system || "$EUID" != 0 ]] || ! systemctl is-active --quiet docker.service; then
        echo no-systemd
        return
    fi
    if [[ ! -f "$template" || -L "$template" ||
          "$(sha256sum -- "$template" | cut -d' ' -f1)" != 9aa7352af82fb42bf96fc473c0b7dd360e8b6ad4b9e61b6f3e9f76298a3ef80a ]]; then
        echo unknown-template
        return
    fi
    if [[ -e "$unit" || -L "$unit" || -L "${unit%/*}/multi-user.target.wants/dataease.service" ||
          "$(systemctl show dataease.service -p LoadState --value)" != not-found ]]; then
        echo existing
        return
    fi
    tmp=$(mktemp "${unit}.XXXXXXXX")
    trap 'rm -f -- "$tmp"' EXIT
    sed -e 's|=/usr/bin/dectl |=/usr/local/bin/dectl |g' -e 's|dectl start$|dectl start --boot|' "$template" >"$tmp"
    chmod 644 "$tmp"
    ln -T -- "$tmp" "$unit"
    owns_boot_service
    systemctl daemon-reload
    [[ "$(systemctl show dataease.service -p FragmentPath --value)" == "$unit" &&
       -z "$(systemctl show dataease.service -p DropInPaths --value)" ]]
    systemctl enable --now dataease.service >&2
    systemctl is-enabled --quiet dataease.service
    systemctl is-active --quiet dataease.service
    echo enabled
)

remove_boot_service() {
    owns_boot_service || return 0
    systemctl disable --now dataease.service
    owns_boot_service
    rm -- "$unit"
    systemctl daemon-reload
}

verify_runtime_paths() {
    local docker_root docker_path compose_path protected
    docker_root=$(docker info --format '{{.DockerRootDir}}')
    [[ "$docker_root" == /* ]]
    if [[ -e "$docker_root" ]]; then docker_root=$(readlink -f -- "$docker_root"); fi
    docker_path=$(readlink -f -- "$(command -v docker)")
    compose_path=""
    if command -v docker-compose >/dev/null 2>&1; then
        compose_path=$(readlink -f -- "$(command -v docker-compose)")
    fi
    for protected in /opt/dataease-operations /etc/docker /etc/systemd /usr/local/bin /usr/bin \
        /usr/local/lib/docker /usr/lib/docker /var/lib/docker /var/lib/containerd /run/docker /run/containerd \
        "$docker_root" "$docker_path" "$compose_path"; do
        [[ -z "$protected" ]] && continue
        if [[ "$protected" == / || "$root/" == "$protected/"* || "$protected/" == "$root/"* ]]; then
            printf '安装目录与 Docker 运行目录重叠，已停止卸载。\n' >&2
            return 1
        fi
    done
}

cleanup_images() {
    local candidate image reference users tags removed=0 retained=0
    for candidate in "$@"; do
        image=${candidate%%|*}
        reference=${candidate#*|}
        users=$(docker ps -aq --filter "ancestor=$image")
        if [[ -n "$users" ]]; then
            ((retained+=1))
            continue
        fi
        if ! tags=$(docker image inspect -f '{{join .RepoTags "\n"}}' "$image" 2>/dev/null); then continue; fi
        # Deleting by ID avoids deleting a replacement image if a tag was moved.
        if [[ -n "$tags" && "$tags" != "$reference" ]]; then
            ((retained+=1))
        elif docker image rm --no-prune "$image" >/dev/null 2>&1; then
            ((removed+=1))
        else
            ((retained+=1))
        fi
    done
    printf '已清理 %d 个实例镜像，保留 %d 个共享或无法安全移除的镜像。\n' "$removed" "$retained"
}

uninstall() {
    local confirmation archive members link ids id image reference engine_id owned_networks seen=""
    local -a images=()
    read -r -p "输入 Compose 项目名 $project 确认卸载，安装目录将归档: " confirmation
    [[ "$confirmation" == "$project" ]] || return 1
    [[ ! -L .ops-install-claim && ! -L .ops-runtime && ! -L .ops-runtime/compose-project ]]
    if [[ "$community" == true ]]; then
        local database=mysql
        if grep -qx 'DE_OPS_VENDOR_COMMUNITY=true' .env; then database=mysql-de; fi
        if grep -Eq '^DE_EXTERNAL_(MYSQL|DB)=true$' .env; then
            [[ "$(compose config --services)" == dataease && "$(project_containers | wc -l)" -eq 1 ]]
        elif [[ "$(compose config --services | sort)" != $'dataease\n'"$database" ]]; then
            return 1
        elif [[ -n "${4:-}" ]]; then
            # A new installation can be interrupted after MySQL starts but before
            # the app is created. Only accept the exact container recorded then.
            [[ "$4" =~ ^[a-f0-9]{64}$ && "$(project_containers)" == "$4" ]]
            [[ "$(docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}}' "$4")" == "$database" ]]
        else
            [[ "$(project_containers | wc -l)" -eq 2 ]]
        fi
    fi
    verify_runtime_paths
    engine_id=$(docker info --format '{{.ID}}')
    [[ -n "$engine_id" ]]
    verify_project
    ids=$(project_containers)
    for id in $ids; do
        read -r image reference <<< "$(docker container inspect -f '{{.Image}} {{.Config.Image}}' "$id")"
        [[ "$image" =~ ^sha256:[0-9a-f]{64}$ ]]
        if [[ "$seen" != *" $image "* ]]; then
            images+=("$image|$reference")
            seen+=" $image "
        fi
    done
    # Preserve all volumes and use the verified project as the teardown boundary.
    remove_boot_service
    compose down --remove-orphans || [[ -z "$(project_containers)" ]]
    ids=$(project_containers)
    if [[ -n "$ids" ]]; then
        verify_project
        docker stop $ids >/dev/null
        docker rm $ids >/dev/null
    fi
    ids=$(project_containers)
    [[ -z "$ids" ]] || return 1
    if docker network inspect "$network" >/dev/null 2>&1; then
        members=$(docker network inspect -f '{{.Internal}}|{{index .Labels "io.dataease.operations.project"}}|{{len .Containers}}' "$network")
        if [[ "$members" == "true|$project|"* ]]; then
            [[ "$members" == "true|$project|0" ]]
            docker network rm "$network" >/dev/null
        fi
    fi
    owned_networks=$(docker network ls -q --filter "label=com.docker.compose.project=$project")
    for id in $owned_networks; do
        members=$(docker network inspect -f '{{len .Containers}}' "$id")
        [[ "$members" == 0 ]]
        docker network rm "$id" >/dev/null
    done
    cleanup_images "${images[@]}"
    [[ "$(docker info --format '{{.ID}}')" == "$engine_id" ]]
    compose version --short >/dev/null
    umask 077
    # The platform uses the same checked archive operation on initial run and retry.
    if [[ "${DEOPS_DEFER_ARCHIVE:-}" == true ]]; then return 0; fi
    if [[ "${OPERATIONS_LOCAL_HOST:-}" == true && -S /run/dataease-host/docker.sock ]]; then
        # The local supervisor archives the bind mount after verifying teardown.
        return 0
    else
        archive=$(mktemp -d "$(dirname -- "$root")/.dataease-uninstalled-XXXXXXXX")
        cd -- "$archive"
        mv -- "$root" "$archive/"
    fi
    link=/usr/local/bin/dectl
    if [[ "$community" == true ]]; then script="$root/bin/dectl"; fi
    if [[ -L "$link" && "$(readlink -- "$link")" == "$script" ]]; then rm -- "$link"; fi
    printf 'DataEase 已卸载，Docker 与 Compose 保持可用。\n'
    printf '归档目录: %s\n' "$archive"
}

action=${1:-help}
case "$action" in
    help|-h|--help)
        printf 'dectl status | version | start | stop | restart | reload'
        if [[ "$native" == false && "$community" == false ]]; then printf ' | uninstall'; fi
        printf '\n'
        ;;
    status)
        verify_project
        compose ps -a
        ;;
    version)
        compose config --images dataease | sed -n 's|^.*/dataease:\(v[23]\.[0-9]*\.[0-9]*\)$|\1|p'
        ;;
    --enable-boot) enable_boot_service ;;
    --remove-boot) remove_boot_service ;;
    start|stop|restart|reload)
        # systemd can start stopped containers even when restart=no. A held
        # deployment must stay stopped until the center releases this receipt.
        if [[ "$action" != stop && ( "${2:-}" == --boot || -n "${INVOCATION_ID:-}" ) &&
              ( -e .ops-runtime/boot-hold || -L .ops-runtime/boot-hold ) ]]; then
            echo "运维中心已暂停该部署的开机自启。请先核对迁移或恢复任务。" >&2
            exit 1
        fi
        verify_project
        if [[ "$action" != stop ]]; then
            for file in .ops-compose-guard.yml .ops-runtime/guard.jar; do
                if [[ ! -f "$file" || ! -s "$file" || -L "$file" ]]; then
                    printf '自动任务保护文件缺失或无效，未启动服务。请在运维中心检查部署。\n' >&2
                    exit 1
                fi
            done
            compose config --quiet
        fi
        case "$action" in
            stop) compose stop ;;
            restart) compose stop; compose up -d --pull never ;;
            start)
                if [[ "${2:-}" == --boot ]]; then
                    # Resume the exact containers verified at installation. A second
                    # compose up can recreate the app, losing its guard mounts.
                    [[ -n "$(project_containers)" ]]
                    compose start
                else
                    compose up -d --pull never
                fi
                ;;
            *) compose up -d --pull never ;;
        esac
        ;;
    uninstall)
        uninstall "$@"
        ;;
    *)
        printf '不支持的命令。请查看 dectl --help。\n' >&2
        exit 2
        ;;
esac
