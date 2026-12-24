#!/bin/bash
# The input is an installation root from the verified task and a server-issued receipt.
# Never discover archives by listing the parent, and never source archived files.
set -euo pipefail
umask 077
action=$1
mode=$2
root=$3
receipt=$4
# Bind an interrupted removal to its exact directory, claim and Compose definition.
# Do not source the deployment or rely on the project name alone.
if [[ "$action" == identify || "$action" == resume || "$action" == check-mounted ]]; then
    project=$receipt
    [[ "$project" =~ ^[a-z0-9][a-z0-9_-]*$ && "$root" == /*/* && "$root" != */ ]]
    identity() {
        [[ "$(realpath -- "$root")" == "$root" && -d "$root/.ops-install-claim" &&
           ! -L "$root/.ops-install-claim" && -f "$root/docker-compose.yml" &&
           ! -L "$root/docker-compose.yml" ]] || return 1
        { printf '%s\n' "$project" "$root"
          stat -c '%i:%w' -- "$root" "$root/.ops-install-claim" "$root/docker-compose.yml" || return 1
          sha256sum -- "$root/docker-compose.yml" || return 1
        } | sha256sum | cut -d' ' -f1
    }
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
    archive=$(mktemp -d "$(dirname -- "$root")/.dataease-uninstalled-XXXXXXXX")
    mv -T -- "$root" "$archive/${root##*/}"
    if [[ -L /usr/local/bin/dectl && "$(readlink -- /usr/local/bin/dectl)" == "$root/bin/dectl" ]]; then
        rm -- /usr/local/bin/dectl
    fi
    receipt=${archive##*-}
    action=seal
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
if [[ "$action" == purge && ! -e "$archive" && ! -L "$archive" ]]; then
    printf 'absent\n'
    exit 0
fi
[[ -d "$archive" && "$(realpath -- "$archive")" == "$archive" ]]
[[ -d "$payload" && ! -L "$payload" ]]
proof() { printf '%s\n' "$root" "$1" "$(stat -c %i -- "$archive")" "$(stat -c %i -- "$payload")"; }
if [[ "$action" == seal ]]; then
    [[ -d "$payload/.ops-install-claim" && ! -L "$payload/.ops-install-claim" ]]
    [[ ! -e "$marker" && ! -L "$marker" ]]
    receipt=$suffix.$(< /proc/sys/kernel/random/uuid)
    (set -C; proof "$receipt" > "$marker")
    printf '%s\n' "$receipt"
    exit 0
fi
[[ ( "$action" == purge || "$action" == verify ) && "$receipt" =~ ^[a-zA-Z0-9]{8}\.[0-9a-f-]{36}$ ]]
[[ -f "$marker" && ! -L "$marker" && "$(stat -c %h -- "$marker")" == 1 ]]
[[ "$(< "$marker")" == "$(proof "$receipt")" ]]
if [[ "$action" == verify ]]; then exit 0; fi
# Refuse unexpected siblings, bind mounts (including same-device mounts) and
# Docker references, even for stopped containers. Mounted mode checks Docker in Go.
shopt -s nullglob dotglob
entries=("$archive"/*)
# Report expected safety blocks separately without exposing file names.
if [[ "$mode" == mounted && -f "$archive/.ops-origin" && ! -L "$archive/.ops-origin" ]]; then
    [[ ${#entries[@]} == 3 && "$(< "$archive/.ops-origin")" =~ ^[0-9a-f]{64}$ ]] || exit 41
else
    [[ ${#entries[@]} == 2 ]] || exit 41
fi
while read -r _ _ _ _ mount _; do
    printf -v mount '%b' "$mount"
    [[ "$mount" != "$archive" && "$mount" != "$archive/"* ]] || exit 42
done < /proc/self/mountinfo
if [[ "$mode" == host ]]; then
    containers=$(docker ps -aq --no-trunc)
    for id in $containers; do
        sources=$(docker inspect --format '{{range .Mounts}}{{println .Source}}{{end}}' "$id")
        while IFS= read -r source; do
            [[ "$source" != "$archive" && "$source" != "$archive/"* ]] || exit 42
        done <<< "$sources"
    done
fi
# Recheck the binding after the daemon queries and work relative to the verified directory.
cd -P -- "$archive"
[[ "$PWD" == "$archive" && ! -L "./${root##*/}" && ! -L .ops-uninstalled ]]
[[ "$(< .ops-uninstalled)" == "$(proof "$receipt")" ]]
rm -rf --one-file-system -- "./${root##*/}"
[[ ! -e "./${root##*/}" && ! -L "./${root##*/}" ]]
if [[ "$mode" == mounted ]]; then rm -f -- .ops-origin; fi
rm -- .ops-uninstalled
rmdir -- "$archive"
printf 'removed\n'
