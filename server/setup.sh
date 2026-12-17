#!/usr/bin/env bash
# Hermes server setup, for the Hermes Android app.
#
#   curl -fsSL https://raw.githubusercontent.com/traveler3022/Hermes-Pocket/main/server/setup.sh | sudo bash
#
# Run it on the server where Hermes Agent is installed. Running it again is safe. It:
#   1. installs Tailscale when it is missing and signs this server in (it prints a link),
#   2. gives Hermes a username, a password and a signing secret, kept in ~/.hermes-remote.env
#      and ~/.hermes/.env (mode 600) of the user Hermes belongs to,
#   3. turns on the gateway Webapp on 127.0.0.1 only and runs Hermes as the hermes-gateway
#      systemd service (retiring any old hermes-dashboard unit), so it starts again at boot,
#   4. shares it inside your tailnet with `tailscale serve` (HTTPS). Never Funnel: nothing on
#      this server is opened to the internet,
#   5. opens a pairing door for 15 minutes, so the server's own Tailscale account's next phone
#      signs in by itself (once); see start_pairing below and server/pair.py.
#
# Options (when piping, put them after `bash -s --`):
#   --new-password   make a new password and secret; every signed-in device has to sign in again
#   --username NAME  login name for a new login (default: admin)
#   --user NAME      the Linux user Hermes is installed for (default: who ran sudo, else root)
#   --port N         gateway Webapp port on 127.0.0.1 (default: 9120)
#
# Guide: server/README.md

# Where this script's companion file (pair.py) is downloaded from: the same branch as this script.
HERMES_POCKET_SERVER=https://raw.githubusercontent.com/traveler3022/Hermes-Pocket/main/server

hermes_setup() {
    set -euo pipefail
    # Nothing here reads the keyboard. Cutting stdin also stops any command from eating the rest
    # of this script when it arrives through a pipe (curl ... | sudo bash).
    exec </dev/null

    local gw_service=hermes-gateway legacy_service=hermes-dashboard
    local port=9120 login_name=admin username_given=0 new_password=0 run_user="" pair_seconds=900

    say() { printf '\n\033[1m%s\033[0m\n' "$*"; }
    fail() { printf '\n\033[1;31mStopped:\033[0m %s\n' "$*" >&2; exit 1; }

    while [ $# -gt 0 ]; do
        case "$1" in
            --new-password) new_password=1 ;;
            --username) login_name="${2:-}"; username_given=1; shift ;;
            --user) run_user="${2:-}"; [ -n "$run_user" ] || fail "--user needs a name"; shift ;;
            --port) port="${2:-}"; shift ;;
            *) fail "Unknown option: $1 (see the top of this script)" ;;
        esac
        shift
    done
    case "$port" in '' | *[!0-9]*) fail "--port needs a number" ;; esac
    [ "$port" -ge 1 ] && [ "$port" -le 65535 ] || fail "--port must be between 1 and 65535"
    case "$login_name" in '' | *[!A-Za-z0-9._-]*) fail "--username can only have letters, digits, '.', '_' and '-'" ;; esac

    [ "$(id -u)" -eq 0 ] || fail "Run it as root or with sudo."
    [ -d /run/systemd/system ] || fail "This needs a Linux server that runs systemd."
    command -v curl >/dev/null || fail "curl is missing. Install it (for example: apt install curl), then run this again."

    # --- Which user Hermes belongs to, and its hermes command ---------------------------------
    home_of() { getent passwd "$1" | cut -d: -f6; }
    has_hermes() {
        local h
        h=$(home_of "$1" || true)
        [ -n "$h" ] && { [ -x "$h/.local/bin/hermes" ] || [ -d "$h/.hermes" ]; }
    }
    if [ -z "$run_user" ]; then
        run_user=root
        if [ -n "${SUDO_USER:-}" ] && [ "$SUDO_USER" != root ] && has_hermes "$SUDO_USER"; then
            run_user=$SUDO_USER
        fi
    fi
    local run_home run_uid run_gid
    run_home=$(home_of "$run_user" || true)
    [ -n "$run_home" ] && [ -d "$run_home" ] || fail "There is no user named $run_user on this server."
    run_uid=$(id -u "$run_user")
    run_gid=$(id -g "$run_user")

    local hermes="" candidate
    for candidate in "$run_home/.local/bin/hermes" "$(command -v hermes || true)" /usr/local/bin/hermes; do
        if [ -n "$candidate" ] && [ -x "$candidate" ]; then
            hermes=$candidate
            break
        fi
    done
    [ -n "$hermes" ] || fail "Hermes Agent is not installed for $run_user. Install it first:
    curl -fsSL https://hermes-agent.nousresearch.com/install.sh | bash
then run this again. If Hermes belongs to another user, add: --user NAME"

    as_hermes_user() {
        local p="$run_home/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        local xdg="/run/user/$run_uid"
        if [ "$run_user" = root ]; then
            if [ -d "$xdg" ]; then
                env HOME="$run_home" USER=root LOGNAME=root XDG_RUNTIME_DIR="$xdg" PATH="$p" "$@"
            else
                env HOME="$run_home" USER=root LOGNAME=root PATH="$p" "$@"
            fi
        elif command -v runuser >/dev/null; then
            if [ -d "$xdg" ]; then
                runuser -u "$run_user" -- env HOME="$run_home" USER="$run_user" LOGNAME="$run_user" XDG_RUNTIME_DIR="$xdg" PATH="$p" "$@"
            else
                runuser -u "$run_user" -- env HOME="$run_home" USER="$run_user" LOGNAME="$run_user" PATH="$p" "$@"
            fi
        else
            if [ -d "$xdg" ]; then
                su -s /bin/sh "$run_user" -c 'HOME=$1 USER=$2 LOGNAME=$2 XDG_RUNTIME_DIR=$3 PATH=$4; shift 4; exec "$@"' sh "$run_home" "$run_user" "$xdg" "$p" "$@"
            else
                su -s /bin/sh "$run_user" -c 'HOME=$1 USER=$2 LOGNAME=$2 PATH=$3; shift 3; exec "$@"' sh "$run_home" "$run_user" "$p" "$@"
            fi
        fi
    }

    as_hermes_user "$hermes" -p default webapp --help >/dev/null 2>&1 ||
        fail "This Hermes Agent is too old (it has no gateway Webapp). Run 'hermes update' as $run_user, then run this again."

    # --- Tailscale --------------------------------------------------------------------------
    if ! command -v tailscale >/dev/null; then
        say "Installing Tailscale…"
        curl -fsSL https://tailscale.com/install.sh | sh
    fi
    systemctl enable --now tailscaled >/dev/null 2>&1 || true

    ts_json() { tailscale status --json --peers=false 2>/dev/null || true; }
    backend_state() { sed -n 's/^ *"BackendState": *"\([^"]*\)".*/\1/p' <<<"$(ts_json)"; }
    local state
    state=$(backend_state)
    if [ "$state" != Running ]; then
        say "Sign this server in to Tailscale: open the link below and log in with the account you will use in the app."
        tailscale up || fail "Tailscale did not come up. Run 'sudo tailscale up' yourself (with your usual flags), then run this again."
        for _ in $(seq 1 15); do
            state=$(backend_state)
            [ "$state" = Running ] && break
            sleep 1
        done
    fi
    [ "$state" = Running ] || fail "Tailscale is not connected (state: ${state:-unknown}). If your tailnet needs device approval, approve this server in the Tailscale admin console, then run this again."

    local name
    name=$(sed -n 's/^ *"DNSName": *"\([^"]*\)".*/\1/p' <<<"$(ts_json)")
    name=${name%%$'\n'*}
    name=${name%.}
    [ -n "$name" ] || fail "Tailscale gave this server no name. Turn on MagicDNS in the Tailscale admin console (DNS page), then run this again."
    local url="https://$name"

    # --- Check that the port is free (or owned by Hermes itself) ------------------------------
    local sys_unit="/etc/systemd/system/$gw_service.service"
    local user_unit="$run_home/.config/systemd/user/$gw_service.service"
    local gw_active=0 dash_active=0
    systemctl is-active --quiet "$gw_service" 2>/dev/null && gw_active=1
    [ "$gw_active" = 0 ] && as_hermes_user systemctl --user is-active --quiet "$gw_service" 2>/dev/null && gw_active=1
    systemctl is-active --quiet "$legacy_service" 2>/dev/null && dash_active=1

    listeners() { ss -ltnp "sport = :$port" 2>/dev/null || ss -ltn "sport = :$port" 2>/dev/null || true; }
    if command -v ss >/dev/null; then
        local cur_listeners lpid cgroup_file
        cur_listeners=$(listeners)
        if grep -q '^LISTEN' <<<"$cur_listeners"; then
            if [ "$gw_active" = 0 ] && [ "$dash_active" = 0 ]; then
                fail "Something else already uses port $port (a Hermes server started by hand?). Stop it or pick another port with --port, then run this again."
            fi
            if grep -q 'pid=[0-9]' <<<"$cur_listeners"; then
                while IFS= read -r lpid; do
                    [ -n "$lpid" ] || continue
                    cgroup_file="/proc/$lpid/cgroup"
                    if [ -r "$cgroup_file" ] && ! grep -q -E "/($gw_service|$legacy_service)\.service" "$cgroup_file"; then
                        fail "Something else already uses port $port (PID $lpid). Stop it or pick another port with --port, then run this again."
                    fi
                done <<<"$(grep -o 'pid=[0-9]*' <<<"$cur_listeners" | cut -d= -f2)"
            fi
        fi
    fi

    # --- The Hermes login (kept when it already exists) -------------------------------------
    local env_file="$run_home/.hermes-remote.env"
    local hermes_dir="$run_home/.hermes"
    local hermes_env="$hermes_dir/.env"
    local password="" secret="" kept_name=""
    if [ "$new_password" = 0 ]; then
        local src_env
        for src_env in "$env_file" "$hermes_env"; do
            [ -f "$src_env" ] || continue
            [ -n "$kept_name" ] || kept_name=$(sed -n 's/^HERMES_DASHBOARD_BASIC_AUTH_USERNAME=//p' "$src_env" | tail -n 1)
            [ -n "$password" ] || password=$(sed -n 's/^HERMES_DASHBOARD_BASIC_AUTH_PASSWORD=//p' "$src_env" | tail -n 1)
            [ -n "$secret" ] || secret=$(sed -n 's/^HERMES_DASHBOARD_BASIC_AUTH_SECRET=//p' "$src_env" | tail -n 1)
        done
        if [ "$username_given" = 0 ] && [ -n "$kept_name" ]; then
            login_name=$kept_name
        fi
    fi
    rand_hex() { od -An -N"$1" -tx1 /dev/urandom | tr -d ' \n'; }
    if [ -z "$password" ]; then
        local p
        p=$(rand_hex 10)
        password="${p:0:4}-${p:4:4}-${p:8:4}-${p:12:4}-${p:16:4}"
    fi
    [ -n "$secret" ] || secret=$(rand_hex 32)

    write_auth_env() {
        local target="$1" strip_re="$2" tmp
        tmp=$(mktemp "$target.XXXXXX")
        {
            if [ -f "$target" ]; then
                grep -v -E "$strip_re" "$target" || true
            fi
            printf '%s\n' \
                "HERMES_DASHBOARD_BASIC_AUTH_USERNAME=$login_name" \
                "HERMES_DASHBOARD_BASIC_AUTH_PASSWORD=$password" \
                "HERMES_DASHBOARD_BASIC_AUTH_SECRET=$secret" \
                "HERMES_DASHBOARD_PUBLIC_URL=$url"
        } >"$tmp"
        chmod 600 "$tmp"
        chown "$run_user:$run_gid" "$tmp"
        mv -f "$tmp" "$target"
    }

    # ~/.hermes-remote.env holds only the remote login (what pair.py reads); ~/.hermes/.env feeds hermes-gateway.
    write_auth_env "$env_file" '^HERMES_DASHBOARD_(BASIC_AUTH_USERNAME|BASIC_AUTH_PASSWORD|BASIC_AUTH_SECRET|PUBLIC_URL)='
    if [ ! -d "$hermes_dir" ]; then
        install -d -m 700 -o "$run_user" -g "$run_gid" "$hermes_dir"
    fi
    write_auth_env "$hermes_env" '^HERMES_DASHBOARD_(BASIC_AUTH_USERNAME|BASIC_AUTH_PASSWORD|BASIC_AUTH_PASSWORD_HASH|BASIC_AUTH_SECRET|PUBLIC_URL)='

    # --- The gateway Webapp, on 127.0.0.1 only ------------------------------------------------
    as_hermes_user "$hermes" -p default config set webapp.enabled true >/dev/null
    as_hermes_user "$hermes" -p default config set webapp.host 127.0.0.1 >/dev/null
    as_hermes_user "$hermes" -p default config set webapp.port "$port" >/dev/null
    as_hermes_user "$hermes" -p default config set webapp.public_url "$url" >/dev/null

    if [ "$dash_active" = 1 ] || systemctl is-enabled --quiet "$legacy_service" 2>/dev/null; then
        say "Stopping the old $legacy_service service (the gateway serves it now)…"
        systemctl disable --now "$legacy_service" >/dev/null 2>&1 || true
    fi

    if command -v loginctl >/dev/null; then
        loginctl enable-linger "$run_user" >/dev/null 2>&1 || true
        systemctl start "user@$run_uid.service" >/dev/null 2>&1 || true
    fi

    local gw_scope=""
    stop_gateway() {
        as_hermes_user "$hermes" -p default config set webapp.enabled false >/dev/null 2>&1 || true
        if [ "$gw_scope" = system ]; then
            systemctl stop "$gw_service" >/dev/null 2>&1 || true
        elif [ "$gw_scope" = user ]; then
            as_hermes_user systemctl --user stop "$gw_service" >/dev/null 2>&1 || true
        fi
    }
    gateway_logs() {
        if [ "$gw_scope" = system ]; then
            journalctl -u "$gw_service" -n 30 --no-pager >&2 || true
        elif [ "$gw_scope" = user ]; then
            as_hermes_user journalctl --user -u "$gw_service" -n 30 --no-pager >&2 ||
                journalctl "_UID=$run_uid" -n 30 --no-pager >&2 || true
        fi
    }

    say "Starting the Hermes gateway on 127.0.0.1:$port…"
    if [ -f "$sys_unit" ] && [ ! -f "$user_unit" ]; then
        gw_scope=system
        systemctl enable "$gw_service" >/dev/null 2>&1 || true
        systemctl restart "$gw_service"
    elif [ -f "$user_unit" ]; then
        gw_scope=user
        as_hermes_user systemctl --user enable "$gw_service" >/dev/null 2>&1 || true
        if as_hermes_user systemctl --user is-active --quiet "$gw_service"; then
            as_hermes_user "$hermes" -p default gateway restart
        else
            as_hermes_user "$hermes" -p default gateway start
        fi
    elif { ! command -v systemd-detect-virt >/dev/null || ! systemd-detect-virt --container >/dev/null 2>&1; } &&
         { [ -S "/run/user/$run_uid/bus" ] || [ -S "/run/user/$run_uid/systemd/private" ]; }; then
        gw_scope=user
        as_hermes_user "$hermes" -p default gateway install --start-now --start-on-login
    else
        gw_scope=system
        SUDO_USER="$run_user" "$hermes" gateway install --system --run-as-user "$run_user" --start-now --start-on-login
    fi

    local status=""
    for _ in $(seq 1 60); do
        status=$(curl -fsS -m 3 "http://127.0.0.1:$port/api/status" 2>/dev/null) && break
        status=""
        sleep 1
    done
    if [ -z "$status" ]; then
        gateway_logs
        fail "The Hermes gateway did not start on 127.0.0.1:$port (its log is above)."
    fi
    if command -v ss >/dev/null; then
        local line
        while IFS= read -r line; do
            case "$line" in
                LISTEN*" 127.0.0.1:$port "* | LISTEN*" [::1]:$port "*) ;;
                LISTEN*)
                    stop_gateway
                    fail "Hermes listened on more than 127.0.0.1, so it was stopped: $line"
                    ;;
            esac
        done <<<"$(ss -ltn "sport = :$port" 2>/dev/null || true)"
    fi
    if ! grep -q '"auth_required": *true' <<<"$status"; then
        stop_gateway
        fail "Hermes came up without a login, so it was stopped. Check $hermes_env."
    fi
    grep -q 'native_pkce' <<<"$status" ||
        printf '\nWarning: this Hermes is too old for signing in from the app. Run: hermes update\n' >&2

    # --- Share it inside the tailnet only ----------------------------------------------------
    say "Sharing Hermes inside your tailnet only (tailscale serve)…"
    printf 'If Tailscale prints a link to turn on HTTPS, open it and turn HTTPS on. This waits for it.\n'
    tailscale serve --bg "http://127.0.0.1:$port"
    if grep -qF "\"$name:443\": true" <<<"$(tailscale serve status --json 2>/dev/null || true)"; then
        stop_gateway
        fail "Tailscale Funnel is on for $name, which puts it on the internet, so Hermes was stopped. Turn Funnel off (sudo tailscale funnel --https=443 off), then run this again."
    fi

    # --- Pairing: the owner's next phone gets the login by itself, once ----------------------
    # A tiny door behind Tailscale Serve hands the Hermes login to the first device that asks
    # while signed in to Tailscale as this server's own account. Serve itself sets that identity
    # (Tailscale-User-Login) and drops any copy the caller sent; Funnel and tagged devices get
    # none. After one hand-over or $pair_seconds seconds the door stops, removes its Serve path
    # and its files, and nothing starts it again at boot.
    note() { printf '\nNote: %s\n' "$*" >&2; }
    start_pairing() {
        local pair_service=hermes-pocket-pair pair_path=/hermes-pocket-pair pair_dir=/run/hermes-pocket-pair
        local ts owner py="" candidate tailscale_bin
        tailscale_bin=$(command -v tailscale)
        # A door left open by an earlier run closes first (that also removes its files).
        systemctl stop "$pair_service" >/dev/null 2>&1 || true

        ts=$(ts_json)
        if grep -q '"Tags":' <<<"$ts"; then
            note "This server is a tagged Tailscale device, so the app can't sign in by itself. Enter the login in the app."
            return 1
        fi
        owner=$(sed -n 's/^ *"LoginName": *"\([^"]*\)".*/\1/p' <<<"$ts")
        owner=${owner%%$'\n'*}
        if [ -z "$owner" ]; then
            note "Tailscale did not say which account this server belongs to, so the app can't sign in by itself. Enter the login in the app."
            return 1
        fi
        for candidate in "$(command -v python3 || true)" /usr/local/lib/hermes-agent/venv/bin/python3 "$run_home/.hermes/hermes-agent/venv/bin/python3"; do
            if [ -n "$candidate" ] && [ -x "$candidate" ]; then
                py=$candidate
                break
            fi
        done
        if [ -z "$py" ]; then
            note "No python3 found, so the app can't sign in by itself. Enter the login in the app."
            return 1
        fi

        rm -rf "$pair_dir"
        mkdir -m 700 "$pair_dir" || return 1
        printf '%s\n' "$owner" >"$pair_dir/owner" || return 1
        if ! curl -fsSL --max-time 60 "$HERMES_POCKET_SERVER/pair.py" -o "$pair_dir/pair.py"; then
            note "Could not download the pairing door ($HERMES_POCKET_SERVER/pair.py). Enter the login in the app."
            return 1
        fi
        cat >"/etc/systemd/system/$pair_service.service" <<EOF || return 1
[Unit]
Description=Hermes Pocket pairing: the server's own Tailscale account gets the Hermes login once, then this stops
After=network.target tailscaled.service

[Service]
ExecStart=$py -I $pair_dir/pair.py $pair_dir/pair.sock $env_file $pair_dir/owner $pair_seconds
ExecStopPost=-+$tailscale_bin serve --set-path $pair_path off
RuntimeMaxSec=$((pair_seconds + 60))
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=strict
ProtectHome=read-only
RuntimeDirectory=${pair_dir#/run/}
RuntimeDirectoryMode=0700
EOF
        systemctl daemon-reload
        if ! systemctl start "$pair_service"; then
            note "The pairing door did not start (journalctl -u $pair_service). Enter the login in the app."
            return 1
        fi
        for _ in $(seq 1 20); do
            [ -S "$pair_dir/pair.sock" ] && break
            sleep 0.5
        done
        if [ ! -S "$pair_dir/pair.sock" ] || ! "$tailscale_bin" serve --bg --set-path "$pair_path" "unix:$pair_dir/pair.sock" >/dev/null; then
            systemctl stop "$pair_service" >/dev/null 2>&1 || true
            note "The pairing door could not be shared through Tailscale (journalctl -u $pair_service). Enter the login in the app."
            return 1
        fi
    }
    local pairing=0
    if start_pairing; then
        pairing=1
    fi

    say "Done. Hermes listens only on 127.0.0.1; only your own Tailscale devices can reach it."
    if [ "$pairing" = 1 ]; then
        cat <<EOF

In the Hermes app: Settings → Server
  1. Sign in to Tailscale with the same account as this server.
  2. Tap ${name%%.*} in the list, then Connect. The app signs in to Hermes by itself.
     This works for one phone, within $((pair_seconds / 60)) minutes. Later, or for another phone,
     run this command again, or enter the Hermes login by hand:
       Username: $login_name
       Password: $password
EOF
    else
        cat <<EOF

In the Hermes app: Settings → Server
  1. Sign in to Tailscale with the same account as this server, then tap ${name%%.*} in the list.
  2. Enter the Hermes login:
       Username: $login_name
       Password: $password
EOF
    fi
    cat <<EOF

Server address: $url
Hermes: $hermes (user $run_user)
The login is kept in $env_file (and ~/.hermes/.env). For a new password, run this again with --new-password.
The first connection can take up to a minute while Tailscale gets the HTTPS certificate.
EOF
}

hermes_setup "$@"
