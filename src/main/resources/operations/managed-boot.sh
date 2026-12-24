# Keep a stopped, platform-managed deployment stopped across a host reboot.
# MySQL and the vendor Compose files must remain untouched.
set -euo pipefail
umask 077
action=$1 root=$2 project=$3 launcher=$4
unit=/etc/systemd/system/dataease.service
state=.ops-runtime/boot-hold
cd -- "$root"
[[ "$action" == hold || "$action" == resume ]] || exit 1
[[ "$(pwd -P)" == "$root" && ! -L .ops-runtime && ! -L "$state" ]] || exit 1
[[ ! -e "$state" || -f "$state" ]] || exit 1
if [[ "$action" == resume && ! -e "$state" ]]; then exit 0; fi

owns_unit() {
    [[ -L /usr/local/bin/dectl && "$(readlink -- /usr/local/bin/dectl)" == "$root/bin/dectl" &&
       -f "$unit" && ! -L "$unit" &&
       "$(sha256sum -- "$unit" | cut -d' ' -f1)" == b349f8632fad28eda33f1b18f25941cbaebaa1393e65fbb746f868be8cc92e87 &&
       -f bin/dectl && ! -L bin && ! -L bin/dectl &&
       ( "$(sha256sum -- bin/dectl | cut -d' ' -f1)" == "$launcher" ||
         "$(sha256sum -- bin/dectl | cut -d' ' -f1)" == f92cfd957be02cd72b554c0b98171b6c4319830015ac433cb920ad5ff3535f09 ) &&
       -f .ops-runtime/compose-project && ! -L .ops-runtime/compose-project &&
       "$(cat .ops-runtime/compose-project)" == "$project" &&
       "$(systemctl show dataease.service -p FragmentPath --value)" == "$unit" &&
       -z "$(systemctl show dataease.service -p DropInPaths --value)" ]]
}
if ! owns_unit; then
    [[ ! -e "$state" ]] || exit 1
    echo unmanaged
    exit 0
fi

# Never use an ID read from disk as the target of a Docker command. Recheck
# ownership, and leave containers recreated by Compose on their new policies.
ids=$(docker ps --all --quiet --no-trunc --filter "label=com.docker.compose.project=$project" \
    --filter "label=com.docker.compose.project.working_dir=$root")
[[ -n "$ids" ]] || exit 1
format='{{.Id}} {{index .Config.Labels "com.docker.compose.service"}} {{.State.Running}} {{.HostConfig.RestartPolicy.Name}}'
containers=$(docker inspect --type container --format "$format" $ids)
changed=()
while read -r id service running restart; do
    case "$service" in dataease|etcd|apisix|api|task-actuator) ;; *) continue ;; esac
    [[ "$id" =~ ^[0-9a-f]{64}$ ]] || exit 1
    if [[ "$action" == hold ]]; then
        [[ "$running" == false ]] || exit 1
        if [[ "$restart" == always ]]; then changed+=("$id"); fi
    elif [[ "$restart" == no ]] && grep -Fxq -- "$id" "$state"; then
        changed+=("$id")
    fi
done <<<"$containers"

if [[ "$action" == hold ]]; then
    enabled=$(systemctl is-enabled dataease.service || true)
    [[ "$enabled" == enabled || "$enabled" == disabled ]] || exit 1
    # Save before either operation so an interrupted hold can be undone.
    tmp=$(mktemp .ops-runtime/.boot-hold.XXXXXX)
    trap 'rm -f -- "$tmp"' EXIT
    if [[ -e "$state" ]]; then
        cat -- "$state" >"$tmp"
    else
        printf '%s\n' "$enabled" >"$tmp"
    fi
    if (( ${#changed[@]} )); then printf '%s\n' "${changed[@]}" >>"$tmp"; fi
    mv -T -- "$tmp" "$state"
    if [[ "$enabled" == enabled ]]; then systemctl disable --quiet dataease.service; fi
    [[ "$(systemctl is-enabled dataease.service || true)" == disabled ]] || exit 1
    if (( ${#changed[@]} )); then docker update --restart=no "${changed[@]}" >/dev/null; fi
    echo held
else
    read -r enabled <"$state"
    [[ "$enabled" == enabled || "$enabled" == disabled ]] || exit 1
    if (( ${#changed[@]} )); then docker update --restart=always "${changed[@]}" >/dev/null; fi
    if [[ "$enabled" == enabled ]]; then
        systemctl enable --quiet dataease.service
        systemctl is-enabled --quiet dataease.service
    fi
    rm -- "$state"
    echo restored
fi
