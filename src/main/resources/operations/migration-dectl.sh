#!/bin/bash
# Same operation for the host agent (fixed mounts) and SSH / native installations.
set -euo pipefail
umask 077
action=$1 source_root=$2 target_root=$3 project=$4 expected=$5 bin=$6 system=$7
link=$bin/dectl
target=$target_root/bin/dectl

result() { printf '%s\n' "$1"; exit 0; }
exists() { [[ -e "$1" || -L "$1" ]]; }
points_to() { [[ -L "$1" && "$(readlink -- "$1")" == "$2" ]]; }

# Existing deployments may still use the launcher from before two-phase archiving.
known_launcher() { [[ "$1" == "$expected" || "$1" == e0fa8a48f8f6785a43f69852d90d3e7915c5dac270896467b7d0ca5e8ebc9026 || "$1" == 708a6452aee6e132428fe4c743200885c2902d21097d20100ae24b7bb7c6a7d7 || "$1" == f92cfd957be02cd72b554c0b98171b6c4319830015ac433cb920ad5ff3535f09 ]]; }

# Never run or source an existing script. The vendor installer writes a regular
# file and a second symlink in /usr/bin. Managed installs use a direct symlink.
source_command() {
    local file=$1
    if [[ -L "$file" ]]; then
        points_to "$file" "$source_root/bin/dectl" ||
            { points_to "$file" "$source_root/.ops-runtime/dectl" &&
                [[ -f "$source_root/.ops-runtime/native-project" && ! -L "$source_root/.ops-runtime/native-project" ]] &&
                known_launcher "$(sha256sum -- "$source_root/.ops-runtime/dectl" | cut -d' ' -f1)"; }
        return
    fi
    [[ -f "$file" && -x "$file" && "$source_root" == */dataease2.0 ]] &&
        grep -Fqx -- "DE_BASE=${source_root%/dataease2.0}" "$file" &&
        grep -Fqx -- 'DE_RUNNING_BASE=${DE_BASE}/dataease2.0' "$file"
}

target_command() {
    # A pending migration may have installed its verified CLI before the
    # supervisor took over local uninstall archiving.
    local digest
    digest=$(sha256sum -- "$target" | cut -d' ' -f1) || return 1
    known_launcher "$digest" || [[ "$digest" == f2d24e99df328b6a33573b50fbb5e59d34ba6873222daf1d369bbe2854d1f737 || "$digest" == 60bb77aaddd69959248a1001a7f3a720bd67877edab1cf41b0809fca6e5ad9ca || "$digest" == bd023afb975e592bbcfc58b601ddc7ed8b702260a678f42db7915af9b00dba2b ||
       "$digest" == af4ba769a8ce4fb76041873f06c20e63a6d91cba0069b629b3903d36d90c8585 ||
       "$digest" == 497984b0971481b7a75ad0f9006e1a2bc94df98de77109a7ff6d0d2c74312deb ]]
}

[[ -d "$bin" && -w "$bin" ]] || result denied
if exists "$system/dectl" && ! points_to "$system/dectl" /usr/local/bin/dectl; then
    result occupied
fi
if [[ "$action" == check-native || "$action" == adopt-native ]]; then
    # Never execute the existing command. Keep it in the host bin directory.
    [[ "$target_root" =~ ^(/[^/]+)+/dataease[23]\.0$ && "$project" =~ ^[a-z0-9][a-z0-9_-]{0,62}$ ]] || result invalid
    runtime=$target_root/.ops-runtime
    target=$runtime/dectl
    [[ -d "$target_root" && ! -L "$target_root" && ! -L "$runtime" ]] || result invalid
    old=$bin/.$project.dectl-native
    if points_to "$link" "$target"; then
        [[ -f "$old" && ! -L "$old" && -f "$target" && ! -L "$target" &&
           "$(cat -- "$runtime/native-project")" == "$project" ]] &&
            known_launcher "$(sha256sum -- "$target" | cut -d' ' -f1)" || result invalid
        result managed
    fi
    [[ -f "$link" && ! -L "$link" && -x "$link" && ! -L "$old" ]] || result occupied
    if exists "$old" && [[ ! "$link" -ef "$old" ]]; then result occupied; fi
    grep -Fqx -- "DE_BASE=${target_root%/*}" "$link" &&
        grep -Fqx -- 'DE_RUNNING_BASE=${DE_BASE}/'"${target_root##*/}" "$link" || result occupied
    if [[ "$action" == check-native ]]; then
        sha256sum -- "$link" | cut -d' ' -f1
        exit 0
    fi
    [[ -f "$target" && ! -L "$target" && ! -L "$runtime/native-project" &&
        "$(sha256sum -- "$target" | cut -d' ' -f1)" == "$expected" &&
        "$(cat -- "$runtime/native-project")" == "$project" ]] || result invalid
    stage=$(mktemp -d "$bin/.native-XXXXXXXX")
    trap 'rm -f -- "$stage/dectl"; rmdir -- "$stage"' EXIT
    ln -s -- "$target" "$stage/dectl"
    # Recheck the exact approved original after staging, including a retry after interruption.
    [[ "${8:-}" =~ ^[a-f0-9]{64}$ ]] || result invalid
    if ! exists "$old"; then ln -- "$link" "$old" || result occupied; fi
    [[ "$old" -ef "$link" && ! -L "$old" && "$(sha256sum -- "$old" | cut -d' ' -f1)" == "$8" ]] ||
        { rm -f -- "$old"; result occupied; }
    if ! mv -Tf -- "$stage/dectl" "$link"; then rm -f -- "$old"; result denied; fi
    result managed
fi
if [[ "$action" == check ]]; then
    # Managed units pass --boot. Older launchers cannot honor that contract.
    unit=/etc/systemd/system/dataease.service
    if [[ -f "$target" && ! -L "$target" && -f "$unit" && ! -L "$unit" ]]; then
        case "$(sha256sum -- "$unit" | cut -d' ' -f1)" in
            b349f8632fad28eda33f1b18f25941cbaebaa1393e65fbb746f868be8cc92e87|9aa7352af82fb42bf96fc473c0b7dd360e8b6ad4b9e61b6f3e9f76298a3ef80a)
                known_launcher "$(sha256sum -- "$target" | cut -d' ' -f1)" || result incompatible ;;
        esac
    fi
    if exists "$link" && ! source_command "$link" && ! points_to "$link" "$target"; then
        result occupied
    fi
    result ready
fi

[[ "$project" =~ ^deops-v3-[a-f0-9]{12}$ && "$expected" =~ ^[0-9a-f]{64}$ &&
   "$source_root" != "$target_root" && ! -L "$target_root" && ! -L "$target_root/bin" &&
   -d "$target_root/.ops-install-claim" && ! -L "$target_root/.ops-install-claim" &&
   ! -L "$target_root/.ops-runtime" && ! -L "$target_root/.ops-runtime/compose-project" &&
   -f "$target_root/.ops-runtime/compose-project" &&
   "$(cat -- "$target_root/.ops-runtime/compose-project")" == "$project" &&
   -f "$target" && -x "$target" && ! -L "$target" ]] && target_command || result invalid

# All replacements are local to the same filesystem. Keep the original V2
# command intact for compensation if the acceptance transaction cannot commit.
previous=$bin/.$project.dectl-v2
if [[ "$action" == inspect-return ]]; then
    if points_to "$link" "$target"; then
        if ! exists "$previous"; then result created; fi
        source_command "$previous" || result occupied
        result replaced
    fi
    if ! exists "$link" && ! exists "$previous"; then result missing; fi
    source_command "$link" || result occupied
    if exists "$previous"; then
        [[ "$(stat -c '%d:%i' -- "$link")" == "$(stat -c '%d:%i' -- "$previous")" ]] || result occupied
    fi
    result source
fi
if [[ "$action" == restore ]]; then
    points_to "$link" "$target" && source_command "$previous" || result occupied
    mv -Tf -- "$previous" "$link" || result denied
    source_command "$link" || result unknown
    result restored
fi
if [[ "$action" == remove-new ]]; then
    points_to "$link" "$target" && ! exists "$previous" || result occupied
    rm -- "$link" || result denied
    result restored
fi
[[ "$action" == promote ]] || result invalid
if points_to "$link" "$target"; then result current; fi
if ! exists "$link"; then
    ! exists "$previous" || result occupied
    ln -sT -- "$target" "$link" || result denied
    points_to "$link" "$target" || result unknown
    result created
fi

source_command "$link" || result occupied
# Do not follow a symlink to the source installation when saving the old entry.
if ! exists "$previous"; then
    ln -PT -- "$link" "$previous" || result denied
fi
staging=$(mktemp -d "$bin/.dectl-switch-XXXXXXXX") || result denied
trap 'rm -f -- "$staging/dectl"; rmdir -- "$staging"' EXIT
ln -s -- "$target" "$staging/dectl" || result denied
source_command "$previous" || result occupied
original=$(stat -c '%d:%i' -- "$previous") || result denied
[[ "$(stat -c '%d:%i' -- "$link")" == "$original" ]] || result occupied
mv -Tf -- "$staging/dectl" "$link" || result denied
points_to "$link" "$target" || result unknown
result replaced
