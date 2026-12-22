# Sourced via BASH_ENV only in the private, verified install.sh process.
# Interpose at the vendor's main call, after it has defined its functions.
unset BASH_ENV
umask 077
phase() { printf 'deops-install:%s\n' "$1" >&3; }
stop_install() { phase "$1"; exit 1; }

# Older installers assume gettext is present. Never evaluate template values.
if ! command -v envsubst >/dev/null; then
    envsubst() {
        awk '{ line=$0; while(match(line,/\$\{DE_[A-Z0-9_]+\}/)){
            printf "%s%s",substr(line,1,RSTART-1),ENVIRON[substr(line,RSTART+2,RLENGTH-3)]
            line=substr(line,RSTART+RLENGTH)
        } print line }'
    }
fi
cp() { command cp "$@" || stop_install copy; }
curl() { stop_install offline; }
# These are the only sourced files used by a verified fresh installation.
source() {
    case "$1" in
        ./install.sh|"$CURRENT_DIR/install.conf"|"$CURRENT_DIR/dataease/bin/sync-auth.sh") builtin source "$@" ;;
        *) stop_install conflict ;;
    esac
}
prepare_managed_install() {
    trap - DEBUG
    set +T
    [[ -n "$CURRENT_DIR" && "$CURRENT_DIR" == "$PWD" && -d "$ops_target/.ops-install-claim" &&
       ! -e "$ops_target/.env" && ! -L "$ops_target/.env" &&
       ! -e /usr/bin/dectl && ! -L /usr/bin/dectl ]] || stop_install conflict
    [[ ! -e "$ops_default/.env" && ! -L "$ops_default/.env" ]] || stop_install conflict
    # Do not merge a directory populated by another installer during transfer.
    [[ "$(ls -A -- "$ops_target")" == .ops-install-claim ]] || stop_install conflict
    if [[ "$ops_target" != "$ops_default" ]]; then
        set_run_base_path() {
            DE_RUN_BASE=$ops_target
            CONF_FOLDER=$DE_RUN_BASE/conf
            TEMPLATES_FOLDER=$DE_RUN_BASE/templates
        }
    fi
    update_dectl() {
        [[ "$INSTALL_TYPE" == install && "$DE_RUN_BASE" == "$ops_target" &&
           -s "$DE_RUN_BASE/.env" && -s "$DE_RUN_BASE/conf/application.yml" &&
           -s "$DE_RUN_BASE/docker-compose.yml" ]] || stop_install configuration
        phase configuration-ready
        if [[ "$ops_runtime" == install ]]; then umask 022; phase runtime; fi
        if [[ "$ops_runtime" == compose ]]; then umask 022; fi
    }
    # Prevent a concurrent .env or CLI installation from switching us to upgrade.
    stop_de_service() { [[ "$INSTALL_TYPE" == install ]] || stop_install conflict; }
    # Never modify the operator's firewall and SELinux policies.
    prepare_system_settings() { :; }
    case "$ops_runtime" in
        reuse|repair)
            install_docker() { phase reuse; }
            install_docker_compose() { :; } ;;
        compose)
            install_docker() { phase compose; } ;;
        install)
            [[ -x docker/bin/dockerd && -s docker/service/docker.service ]] || stop_install offline ;;
        *) stop_install runtime-invalid ;;
    esac
    # Hand back to the verified image stream. Only the platform may boot
    # the new application, after checking the actual MySQL and scheduler guard.
    load_de_images() { phase handoff; exit 0; }
    set_de_service() { stop_install unexpected; }
    start_de_service() { stop_install unexpected; }
    phase configure
}
trap 'if [[ "$BASH_COMMAND" == main ]]; then prepare_managed_install; fi' DEBUG
