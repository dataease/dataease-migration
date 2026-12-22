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

# Never run or source an existing script. The vendor installer writes a regular
# file and a second symlink in /usr/bin. Managed installs use a direct symlink.
source_command() {
    local file=$1
    if [[ -L "$file" ]]; then
        points_to "$file" "$source_root/bin/dectl"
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
    [[ "$digest" == "$expected" || "$digest" == bd023afb975e592bbcfc58b601ddc7ed8b702260a678f42db7915af9b00dba2b ||
       "$digest" == 497984b0971481b7a75ad0f9006e1a2bc94df98de77109a7ff6d0d2c74312deb ]]
}

[[ -d "$bin" && -w "$bin" ]] || result denied
if exists "$system/dectl" && ! points_to "$system/dectl" /usr/local/bin/dectl; then
    result occupied
fi
if [[ "$action" == check ]]; then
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
