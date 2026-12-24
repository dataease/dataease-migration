#!/bin/bash
# The input is an installation root from the verified task and a server-issued receipt.
# Never discover archives by listing the parent, and never source archived files.
set -euo pipefail
umask 077
action=$1
mode=$2
root=$3
receipt=$4
moved=false
# Bind an interrupted removal to its exact directory, claim and Compose definition.
# Do not source the deployment or rely on the project name alone.
identity() {
    local dir=${1:-$root} checksum
    [[ "$(realpath -- "$dir")" == "$dir" && -d "$dir/.ops-install-claim" &&
       ! -L "$dir/.ops-install-claim" && -f "$dir/docker-compose.yml" &&
       ! -L "$dir/docker-compose.yml" ]] || return 1
    # Keep the original sha256sum filename even after moving the tree.
    checksum=$(sha256sum < "$dir/docker-compose.yml") || return 1
    { printf '%s\n' "$project" "$root"
      stat -c '%i:%w' -- "$dir" "$dir/.ops-install-claim" "$dir/docker-compose.yml" || return 1
      printf '%s  %s\n' "${checksum%% *}" "$root/docker-compose.yml"
    } | sha256sum | cut -d' ' -f1
}
if [[ "$action" == identify || "$action" == resume || "$action" == check-mounted ]]; then
    project=$receipt
    [[ "$project" =~ ^[a-z0-9][a-z0-9_-]*$ && "$root" == /*/* && "$root" != */ ]]
    if [[ "$action" == identify ]]; then identity; exit; fi
    expected=$5
    [[ "$expected" =~ ^[0-9a-f]{64}$ ]]
    exec 9<"$root"
    flock -n 9 || { printf 'busy\n'; exit 0; }
    matches() {
        local current
        current=$(identity) && [[ "$current" == "$expected" ]]
    }
    matches || { printf 'changed\n'; exit 0; }
    while read -r _ _ _ _ mount _; do
        printf -v mount '%b' "$mount"
        if [[ "$mount" == "$root/"* || ( "$action" == resume && "$mount" == "$root" ) ]]; then
            printf 'mounted\n'; exit 0
        fi
    done < /proc/self/mountinfo
    for label in "project=$project" "project.working_dir=$root"; do
        ids=$(docker ps -aq --filter "label=com.docker.compose.$label")
        [[ -z "$ids" ]] || { printf 'busy\n'; exit 0; }
    done
    if [[ "$action" == check-mounted ]]; then printf 'ready\n'; exit 0; fi
    containers=$(docker ps -aq --no-trunc)
    for id in $containers; do
        sources=$(docker inspect --format '{{range .Mounts}}{{println .Source}}{{end}}' "$id")
        while IFS= read -r source; do
            if [[ -n "$source" && ( "$source" == / || "$source" == "$root" || "$source" == "$root/"* || "$root" == "$source/"* ) ]]; then
                printf 'mounted\n'; exit 0
            fi
        done <<< "$sources"
    done
    matches || { printf 'changed\n'; exit 0; }
    suffix=$6
    [[ "$mode" == host && "$suffix" =~ ^[a-zA-Z0-9]{8}$ ]]
    archive=${root%/*}/.dataease-uninstalled-$suffix
    # A prior attempt may have stopped immediately after mkdir.
    if ! mkdir -m 700 -- "$archive" 2>/dev/null; then
        [[ -d "$archive" && ! -L "$archive" && -O "$archive" && "$(stat -c %a -- "$archive")" == 700 ]]
        entries=$(ls -A -- "$archive")
        [[ -z "$entries" ]]
    fi
    [[ ! -e "$archive.purging" && ! -L "$archive.purging" ]]
    mv -nT -- "$root" "$archive/${root##*/}"
    [[ ! -e "$root" && ! -L "$root" ]]
    receipt=$suffix
    action=recover
    moved=true
fi
suffix=${receipt%%.*}
[[ "$root" == /*/* && "$root" != */ && "$suffix" =~ ^[a-zA-Z0-9]{8}$ ]]
parent=${root%/*}
case "$mode" in
    mounted) parent=/opt/dataease-operations ;;
    host) ;;
    *) exit 1 ;;
esac
[[ -d "$parent" && "$(realpath -- "$parent")" == "$parent" ]]
archive=$parent/.dataease-uninstalled-$suffix
payload=$archive/${root##*/}
marker=$archive/.ops-uninstalled
journal=$archive.purging
[[ "${root##*/}" != . && "${root##*/}" != .. && "${root##*/}" != .ops-* ]]
proof() { printf '%s\n' "$root" "$1" "$(stat -c %i -- "$archive")" "$(stat -c %i -- "$payload")"; }
# The sealed receipt remains outside the directory from the first delete through rmdir.
# An empty or missing payload alone never proves ownership.
read_proof() {
    local file=$1
    [[ -f "$file" && ! -L "$file" && "$(stat -c %h -- "$file")" == 1 ]]
    mapfile -t binding < "$file"
    [[ ${#binding[@]} == 4 && "${binding[0]}" == "$root" && "${binding[1]}" == "$receipt" &&
       "${binding[2]}" =~ ^[0-9]+$ && "${binding[3]}" =~ ^[0-9]+$ ]]
}
if [[ "$action" == purge && ! -e "$archive" && ! -L "$archive" ]]; then
    if [[ -e "$journal" || -L "$journal" ]]; then
        [[ "$receipt" =~ ^[a-zA-Z0-9]{8}\.[0-9a-f-]{36}$ ]]
        read_proof "$journal"
        rm -- "$journal"
    fi
    printf 'absent\n'
    exit 0
fi
[[ -d "$archive" && "$(realpath -- "$archive")" == "$archive" ]]
exec 8<"$archive"
flock -n 8
if [[ "$action" == recover ]]; then
    [[ "$mode" == host && ! -e "$root" && ! -L "$root" && ! -e "$journal" && ! -L "$journal" ]]
    [[ -d "$payload" && ! -L "$payload" && -O "$archive" && "$(stat -c %a -- "$archive")" == 700 ]]
    if [[ ${moved:-false} != true ]]; then
        project=$5
        expected=$6
        exec 9<"$payload"
        flock -n 9
    fi
    [[ "$project" =~ ^[a-z0-9][a-z0-9_-]*$ && "$expected" =~ ^[0-9a-f]{64}$ ]]
    actual=$(identity "$payload")
    [[ "$actual" == "$expected" ]]
    if [[ -L /usr/local/bin/dectl && "$(readlink -- /usr/local/bin/dectl)" == "$root/bin/dectl" ]]; then
        rm -- /usr/local/bin/dectl
    fi
    if [[ -e "$marker" || -L "$marker" ]]; then
        [[ -f "$marker" && ! -L "$marker" && "$(stat -c %h -- "$marker")" == 1 ]]
        mapfile -t saved < "$marker"
        receipt=${saved[1]:-}
        [[ "$receipt" =~ ^[a-zA-Z0-9]{8}\.[0-9a-f-]{36}$ && "${receipt%%.*}" == "$suffix" ]]
        read_proof "$marker"
        [[ "${binding[2]}" == "$(stat -c %i -- "$archive")" && "${binding[3]}" == "$(stat -c %i -- "$payload")" ]]
        printf '%s\n' "$receipt"
        exit 0
    fi
    action=seal
fi
if [[ "$action" == seal ]]; then
    [[ -d "$payload" && ! -L "$payload" && -d "$payload/.ops-install-claim" && ! -L "$payload/.ops-install-claim" ]]
    [[ ! -e "$marker" && ! -L "$marker" && ! -e "$journal" && ! -L "$journal" ]]
    receipt=$suffix.$(< /proc/sys/kernel/random/uuid)
    # A partial write must not leave an unreadable definitive receipt.
    staging=$archive/.ops-sealing
    [[ ! -L "$staging" && ( ! -e "$staging" || ( -f "$staging" && -O "$staging" ) ) ]]
    if [[ -f "$staging" ]]; then rm -- "$staging"; fi
    (set -C; proof "$receipt" > "$staging")
    mv -nT -- "$staging" "$marker"
    [[ ! -e "$staging" ]]
    printf '%s\n' "$receipt"
    exit 0
fi
[[ ( "$action" == purge || "$action" == verify ) && "$receipt" =~ ^[a-zA-Z0-9]{8}\.[0-9a-f-]{36}$ ]]
evidence=$marker
if [[ -e "$journal" || -L "$journal" ]]; then
    [[ "$action" == purge && ! -e "$marker" && ! -L "$marker" ]]
    evidence=$journal
fi
read_proof "$evidence"
archive_id=${binding[2]}
payload_id=${binding[3]}
validate_tree() {
    [[ ! -L "$archive" && "$(stat -c %i -- "$archive")" == "$archive_id" ]]
    if [[ -e "$payload" || -L "$payload" ]]; then
        [[ -d "$payload" && ! -L "$payload" && "$(stat -c %i -- "$payload")" == "$payload_id" ]]
    else
        [[ "$action" == purge ]]
    fi
}
validate_tree
if [[ "$action" == verify ]]; then exit 0; fi
# Refuse unexpected siblings, bind mounts and stopped-container references on every retry.
shopt -s nullglob dotglob
known_entries() {
    local entry
    for entry in "$archive"/*; do
        if [[ "$entry" == "$payload" || "$entry" == "$evidence" ]]; then continue; fi
        [[ "$mode" == mounted && "$entry" == "$archive/.ops-origin" && -f "$entry" &&
           ! -L "$entry" && "$(< "$entry")" =~ ^[0-9a-f]{64}$ ]] || exit 41
    done
}
known_entries
while read -r _ _ _ _ mount _; do
    printf -v mount '%b' "$mount"
    [[ "$mount" != "$journal" && "$mount" != "$archive" && "$mount" != "$archive/"* ]] || exit 42
done < /proc/self/mountinfo
if [[ "$mode" == host ]]; then
    containers=$(docker ps -aq --no-trunc)
    for id in $containers; do
        sources=$(docker inspect --format '{{range .Mounts}}{{println .Source}}{{end}}' "$id")
        while IFS= read -r source; do
            [[ "$source" != "$journal" && "$source" != "$archive" && "$source" != "$archive/"* ]] || exit 42
        done <<< "$sources"
    done
fi
# Recheck after Docker queries. A retry after payload removal can only finish
# the same sealed directory, never a replacement or a new deployment.
cd -P -- "$archive"
[[ "$PWD" == "$archive" && "$(stat -c %i .)" == "$archive_id" ]]
validate_tree
known_entries
if [[ "$evidence" == "$marker" ]]; then
    mv -nT -- "$marker" "$journal"
    [[ ! -e "$marker" && ! -L "$marker" ]]
fi
read_proof "$journal"
[[ "${binding[2]}" == "$archive_id" && "${binding[3]}" == "$payload_id" ]]
if [[ -d "$payload" ]]; then
    validate_tree
    rm -rf --one-file-system -- "./${root##*/}"
fi
[[ ! -e "./${root##*/}" && ! -L "./${root##*/}" ]]
if [[ "$mode" == mounted ]]; then rm -f -- .ops-origin; fi
validate_tree
rmdir -- "$archive"
rm -- "$journal"
printf 'removed\n'
