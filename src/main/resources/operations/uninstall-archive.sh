#!/bin/bash
# The input is an installation root from the verified task and a server-issued receipt.
# Never discover archives by listing the parent, and never source archived files.
set -euo pipefail
umask 077
action=$1
mode=$2
root=$3
receipt=$4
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
[[ "$action" == purge && "$receipt" =~ ^[a-zA-Z0-9]{8}\.[0-9a-f-]{36}$ ]]
[[ -f "$marker" && ! -L "$marker" && "$(stat -c %h -- "$marker")" == 1 ]]
[[ "$(< "$marker")" == "$(proof "$receipt")" ]]
# Refuse unexpected siblings, bind mounts (including same-device mounts) and
# Docker references, even for stopped containers. Mounted mode checks Docker in Go.
shopt -s nullglob dotglob
entries=("$archive"/*)
# Report expected safety blocks separately without exposing file names.
[[ ${#entries[@]} == 2 ]] || exit 41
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
rm -- .ops-uninstalled
rmdir -- "$archive"
printf 'removed\n'
