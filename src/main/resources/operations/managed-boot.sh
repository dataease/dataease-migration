# A stopped Compose service with restart=always can reclaim the migration port
# when Docker restarts. Remember only the actual containers changed here.
set -euo pipefail
umask 077
action=$1 root=$2 project=$3 launcher=$4
app=${5:-dataease} db=${6:-} successor=${7:-} location=${8:-host}
unit=/etc/systemd/system/dataease.service
state=.ops-runtime/boot-hold
cd -- "$root"
# During a launcher handback neither deployment may start at boot. Even a
# customized unit we must never edit can still launch the global dectl.
if [[ "$action" == check-pair ]]; then
    if command -v systemctl >/dev/null || [[ -e "$unit" || -L "$unit" || -d /run/systemd/system ]]; then
        boot=$(systemctl is-enabled dataease.service 2>/dev/null || true)
        case "$boot" in
            disabled|masked) ;;
            not-found) [[ ! -e "$unit" && ! -L "$unit" ]] || { echo pending; exit 0; } ;;
            *) echo pending; exit 0 ;;
        esac
    fi
    action=check-write
fi
case "$action" in hold|write|guard-stop|rearm|park|retire|resume|resume-db|handoff|check-source|check-db|check-retired|check-write) ;; *) exit 1 ;; esac
[[ "$(pwd -P)" == "$root" && ! -L .ops-runtime && ! -L "$state" ]] || exit 1
[[ ! -e "$state" || -f "$state" ]] || exit 1
previous=
if [[ -f "$state" ]]; then
    read -r previous <"$state"
    case "$previous" in containers|enabled|disabled|transferred|transferred-disabled) ;; *) exit 1 ;; esac
elif [[ "$action" == resume* || "$action" == handoff || "$action" == check-source || "$action" == check-db || "$action" == rearm ]]; then
    exit 0
fi
# Compose may have recreated the application before a failed startup.
allow_running=false
if [[ "$action" == guard-stop ]]; then allow_running=true; action=write; fi
if [[ "$action" == rearm ]]; then action=write; fi
# A restart can succeed before the caller finishes restoring the boot receipt.
if [[ "$action" == check-source ]]; then echo pending; exit 0; fi

owns_unit() {
    local owner=$1 fragment overrides digest file dir
    [[ "$location" == host && -f "$unit" && ! -L "$unit" ]] || return 1
    digest=$(sha256sum -- "$unit" | cut -d' ' -f1) || exit 1
    case "$digest" in
        b349f8632fad28eda33f1b18f25941cbaebaa1393e65fbb746f868be8cc92e87) ;;
        9aa7352af82fb42bf96fc473c0b7dd360e8b6ad4b9e61b6f3e9f76298a3ef80a)
            [[ -L /usr/bin/dectl && "$(readlink -f /usr/bin/dectl)" == "$(readlink -f /usr/local/bin/dectl)" ]] || return 1 ;;
        *) return 1 ;;
    esac
    file=/usr/local/bin/dectl
    if [[ -L "$file" ]]; then
        file=$(readlink -- "$file") || exit 1
        dir=${file%/*}
        [[ ( "$dir" == "$owner/bin" || "$dir" == "$owner/.ops-runtime" ) &&
           "$file" == "$dir/dectl" && ! -L "$dir" && -f "$file" && ! -L "$file" ]] || return 1
        digest=$(sha256sum -- "$file" | cut -d' ' -f1) || exit 1
        [[ "$digest" == "$launcher" || "$digest" == e0fa8a48f8f6785a43f69852d90d3e7915c5dac270896467b7d0ca5e8ebc9026 || "$digest" == 708a6452aee6e132428fe4c743200885c2902d21097d20100ae24b7bb7c6a7d7 || "$digest" == f92cfd957be02cd72b554c0b98171b6c4319830015ac433cb920ad5ff3535f09 ]] || return 1
        if [[ "$owner" == "$root" ]]; then
            local marker=.ops-runtime/compose-project
            if [[ "$dir" == "$root/.ops-runtime" ]]; then marker=.ops-runtime/native-project; fi
            [[ -f "$marker" && ! -L "$marker" && "$(cat "$marker")" == "$project" ]] || return 1
        fi
    else
        [[ "$owner" == "$root" && "$root" == */dataease2.0 && -f "$file" && -x "$file" ]] &&
            grep -Fqx -- "DE_BASE=${root%/dataease2.0}" "$file" &&
            grep -Fqx -- 'DE_RUNNING_BASE=${DE_BASE}/dataease2.0' "$file" || return 1
    fi
    fragment=$(systemctl show dataease.service -p FragmentPath --value) || exit 1
    overrides=$(systemctl show dataease.service -p DropInPaths --value) || exit 1
    [[ -n "$fragment" ]] || exit 1
    [[ "$fragment" == "$unit" && -z "$overrides" ]]
}
enable_if_saved() {
    if [[ "$previous" == enabled || "$previous" == transferred ]]; then
        systemctl enable --quiet dataease.service
        systemctl is-enabled --quiet dataease.service
    fi
}
# Replace the receipt before changing startup. Never source it or pass a
# saved ID to Docker. Recreated containers keep their own Compose policies.
save() {
    local header=$1
    mkdir -p .ops-runtime
    tmp=$(mktemp .ops-runtime/.boot-hold.XXXXXX)
    trap 'rm -f -- "$tmp"' EXIT
    printf '%s\n' "$header" >"$tmp"
    if [[ -n "$previous" ]]; then tail -n +2 -- "$state" >>"$tmp"; fi
    if (( ${#changed[@]} )); then printf '%s\n' "${changed[@]}" >>"$tmp"; fi
    mv -T -- "$tmp" "$state"
}
changed=()
if [[ "$action" == handoff ]]; then
    [[ "$previous" != containers ]] || exit 0
    [[ -n "$successor" && "$successor" != "$root" ]] && owns_unit "$successor" || exit 1
    if [[ "$previous" == enabled ]]; then save transferred; fi
    if [[ "$previous" == disabled ]]; then save transferred-disabled; fi
    enable_if_saved
    echo restored
    exit 0
fi
enabled=containers
if [[ "$action" == check-db ]]; then
    # The global launcher may still belong to V3. Its ownership is checked
    # separately before handback. Only inspect the V2 database receipt here.
    [[ -n "$db" ]] || exit 1
elif owns_unit "$root"; then
    enabled=$(systemctl is-enabled dataease.service || true)
    [[ "$enabled" == enabled || "$enabled" == disabled ]] || exit 1
    if [[ "$previous" == containers && "$action" != check-retired ]]; then previous=$enabled; fi
elif [[ "$previous" == enabled || "$previous" == disabled ]]; then
    exit 1
elif [[ "$previous" == transferred* ]]; then
    # The system service now follows the successor. Never toggle it from the predecessor.
    previous=containers
elif [[ "$action" == hold && -z "$previous" ]]; then
    echo unmanaged
    exit 0
fi
# A verified sibling deployment can own the global service after port handoff.
# Only a distinct, canonical managed directory and Compose project qualify.
other_owner() {
    local link dir peer marker name
    [[ -L /usr/local/bin/dectl ]] || return 1
    link=$(readlink -- /usr/local/bin/dectl) || return 1
    dir=${link%/*}
    peer=${dir%/*}
    [[ "$peer" == /* && "$peer" != "$root" && "$(readlink -f -- "$peer")" == "$peer" &&
       ! -L "$peer/.ops-runtime" ]] || return 1
    marker="$peer/.ops-runtime/compose-project"
    if [[ "$dir" == "$peer/.ops-runtime" ]]; then marker="$peer/.ops-runtime/native-project"; fi
    [[ -f "$marker" && ! -L "$marker" ]] || return 1
    name=$(cat -- "$marker") || return 1
    [[ "$name" =~ ^[a-z0-9][a-z0-9_-]*$ && "$name" != "$project" ]] && owns_unit "$peer"
}
# A custom enabled service may run "compose start" independently of Docker.
# Do not take over the service or claim a safe write in that case.
unmanaged=false
if [[ "$location" == host && "$enabled" == containers && "$action" != resume* &&
      "$action" != check-db && ( -e "$unit" || -L "$unit" || -d /run/systemd/system ) ]]; then
    boot=$(systemctl is-enabled dataease.service 2>/dev/null || true)
    case "$boot" in
        disabled|masked) ;;
        enabled) other_owner || unmanaged=true ;;
        not-found) [[ ! -e "$unit" && ! -L "$unit" ]] || unmanaged=true ;;
        *) unmanaged=true ;;
    esac
    if [[ "$unmanaged" == true ]]; then
        if [[ "$action" == check-* ]]; then echo pending; exit 0; fi
        if [[ "$allow_running" != true ]]; then echo unmanaged-enabled; exit 0; fi
    fi
fi
# Restrict the lookup itself. An unrelated one-off or a community deployment's
# auxiliary service may share both project and directory.
services=("$app")
if [[ "${9:-standard}" == enterprise ]]; then services+=(etcd apisix api task-actuator); fi
# A component upgrade owns the MySQL stop receipt, even if we resume a
# rollback while the database is already stopped.
if [[ -n "$db" && "$action" != hold && "$action" != write && "$action" != check-write ]]; then services+=("$db"); fi
if [[ "$action" == check-db ]]; then services=("$db"); fi
ids=()
for name in "${services[@]}"; do
    id=$(docker ps --all --quiet --no-trunc --filter "label=com.docker.compose.project=$project" \
        --filter "label=com.docker.compose.project.working_dir=$root" \
        --filter "label=com.docker.compose.service=$name" --filter "label=com.docker.compose.oneoff=False")
    [[ "$id" != *$'\n'* ]] || exit 1
    if [[ -n "$id" ]]; then ids+=("$id"); fi
done
format='{{.Id}} {{index .Config.Labels "com.docker.compose.service"}} {{.State.Running}} {{.HostConfig.RestartPolicy.Name}}'
if (( ${#ids[@]} )); then
    containers=$(docker inspect --type container --format "$format" "${ids[@]}")
    [[ -n "$containers" ]] || exit 1
elif [[ "$action" == write || "$action" == check-write ]]; then
    # On a fresh rebuild only MySQL may exist. All lookups succeeded.
    containers=
else
    exit 1
fi
while read -r id service running restart; do
    matched=false
    for name in "${services[@]}"; do
        if [[ "$service" == "$name" ]]; then matched=true; break; fi
    done
    [[ "$matched" == true ]] || continue
    if [[ ( "$action" == resume-db || "$action" == check-db ) && "$service" != "$db" ]]; then continue; fi
    if [[ "$service" == "$db" && ( "$action" == hold || "$running" == true && ( "$action" == park || "$action" == retire || "$action" == check-retired ) ) ]]; then continue; fi
    [[ "$id" =~ ^[0-9a-f]{64}$ ]] || exit 1
    if [[ "$action" == resume* || "$action" == check-db ]]; then
        if [[ "$restart" == no ]] && grep -Fxq -- "$id" "$state"; then changed+=("$id"); fi
    else
        [[ "$running" == false || "$allow_running" == true ]] || exit 1
        if [[ "$restart" == always ]]; then changed+=("$id"); fi
    fi
done <<<"$containers"
if [[ "$action" == check-* ]]; then
    if (( ${#changed[@]} )) || [[ "$action" == check-write && "$enabled" == enabled ]] ||
            [[ "$action" == check-retired && ( "$enabled" == enabled || "$previous" == enabled || "$previous" == disabled ) ]]; then
        echo pending
    fi
    exit 0
fi

update_policy() {
    local policy=$1 observed id
    (( ${#changed[@]} )) || return 0
    docker update --restart="$policy" "${changed[@]}" >/dev/null
    observed=$(docker inspect --type container --format "$format" "${changed[@]}")
    for id in "${changed[@]}"; do
        grep -Eq "^$id [^ ]+ (true|false) $policy$" <<<"$observed" || exit 1
    done
}
if [[ "$action" == resume* ]]; then
    update_policy always
    if [[ "$action" == resume-db ]]; then exit 0; fi
    enable_if_saved
    rm -- "$state"
    echo restored
else
    save "${previous:-$enabled}"
    # The local supervisor cannot control the host systemd. Update only a
    # platform-owned launcher at this project's exact path and known digest.
    if [[ "$location" == local && -n "${10:-}" ]]; then
        for file in bin/dectl .ops-runtime/dectl; do
            marker=.ops-runtime/compose-project
            if [[ "$file" == .ops-runtime/* ]]; then marker=.ops-runtime/native-project; fi
            [[ ! -L "${file%/*}" && -f "$file" && ! -L "$file" && -f "$marker" && ! -L "$marker" &&
               "$(cat "$marker")" == "$project" ]] || continue
            digest=$(sha256sum -- "$file" | cut -d' ' -f1)
            [[ " ${11:-} " == *" $digest "* ]] || continue
            if [[ "$file" == bin/* ]]; then
                [[ -d .ops-install-claim && ! -L .ops-install-claim ]] || continue
            fi
            tmp=$(mktemp "${file%/*}/.dectl.XXXXXX")
            printf '%s' "${10}" >"$tmp"
            [[ "$(sha256sum -- "$tmp" | cut -d' ' -f1)" == "$launcher" ]]
            chmod --reference="$file" "$tmp"
            mv -T -- "$tmp" "$file"
        done
    fi
    if [[ "$enabled" == enabled ]]; then systemctl disable --quiet dataease.service; fi
    if [[ "$enabled" != containers ]]; then
        [[ "$(systemctl is-enabled dataease.service || true)" == disabled ]] || exit 1
    fi
    update_policy no
    if [[ "$unmanaged" == true ]]; then echo unmanaged-enabled; exit 0; fi
    # On handback the V2 receipt owns systemd. V3 must not try to re-enable
    # a unit that will point to a different deployment on its next start.
    if [[ "$action" == retire && "$enabled" != containers ]]; then
        previous=containers
        changed=()
        save containers
    fi
    if [[ "$enabled" == containers ]]; then echo containers; else echo held; fi
fi
