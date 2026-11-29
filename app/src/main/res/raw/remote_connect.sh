#!/data/data/com.termux/files/usr/bin/sh
# Termux Studio: Universal Multi-Strategy OpenSSH / SFTP / FTP server connector (POSIX sh).
# Usage: sh studio-remote-connect.sh <action> <id> <host> <port> <user|-> <key|-> <localPort|0> <uiHost|-> <uiPort|0> [authMode] [jumpHost|-]
# Optional env:
#   STUDIO_REMOTE_PASS        - One-shot in-memory password / key passphrase (never written to disk)
#   STUDIO_REMOTE_EXTRA_OPTS  - Optional extra SSH flags (e.g. "-4 -A -C -D 1080 -o ProxyCommand=...")
# Actions: connect-sftp | connect-sftp-files | shell-sftp | files-sftp | connect-ftp | files-ftp
# - Zero inner dialogue or error dumps are written to the terminal.
# - Connection progress is reported via ~/.termux/remote/<id>.status (drives the Loading... overlay).
# - Issues/errors are recorded to ~/.termux/studio_error_events.log and surfaced via Toast notifications.
# - Universal fallback cascade tries all viable auth & transport methods before giving up:
#     1. Server's bound key (batch & passphrase via SSH_ASKPASS)
#     2. Saved password / keyboard-interactive (SSH_ASKPASS + sshpass fallback)
#     3. ~/.ssh/config IdentityFile & active ssh-agent
#     4. Individual local ~/.ssh private keys (auto mode, when server demands publickey)
#     5. Automatic transport recovery: IPv4 (-4) fallback, legacy crypto algorithms, host-key
#        refresh prompt, port-forward skip, no-ControlMaster direct SSH/SFTP, and interactive PTY.
# Auto-generated from res/raw/remote_connect.sh and overwritten on every launch.

ACTION="$1"
ID="$2"
HOST="$3"
PORT="$4"
RUSER="$5"
KEY="$6"
LPORT="$7"
UIHOST="$8"
UIPORT="$9"
AUTH_MODE="${10:-auto}"
JUMP_HOST="${11:--}"

TAG="remote"
SCRIPT_DIR=$(dirname "$0")
# shellcheck source=/dev/null
. "$SCRIPT_DIR/studio-common.sh" || exit 1

STATE_DIR="$HOME/.termux/remote"
SSH_DIR="$HOME/.ssh"
mkdir -p "$STATE_DIR" "$SSH_DIR" 2>/dev/null
chmod 700 "$STATE_DIR" "$SSH_DIR" 2>/dev/null

ERR_EVENTS="$HOME/.termux/studio_error_events.log"
TOAST_EVENTS="$HOME/.termux/studio_toast_events.log"
STATUS_FILE="$STATE_DIR/${ID}.status"

# Short control socket path (< 70 bytes) to stay well below the 104-byte AF_UNIX sun_path limit.
CTL="$STATE_DIR/c_${ID}"
PID_FILE="$STATE_DIR/${ID}.pid"
META_FILE="$STATE_DIR/${ID}.meta"
ERR_LOG="$STATE_DIR/${ID}.$$.err"
KEYS_FILE="$STATE_DIR/${ID}.$$.keys"
ASKPASS=""
TRACK_PID=0

now_ms() {
  _s=$(date +%s 2>/dev/null || echo 0)
  printf '%s000' "$_s"
}

emit_log() {
  _sev="$1"
  _src="$2"
  _msg="$3"
  _clean=$(printf '%s' "$_msg" | tr '\r\n' '  ' | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')
  [ -n "$_clean" ] || return 0
  printf '%s|%s|%s|%s\n' "$(now_ms)" "$_sev" "$_src" "$_clean" >> "$ERR_EVENTS" 2>/dev/null
}

emit_toast() {
  _msg="$1"
  _clean=$(printf '%s' "$_msg" | tr '\r\n' '  ' | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')
  [ -n "$_clean" ] || return 0
  printf '%s\n' "$_clean" >> "$TOAST_EVENTS" 2>/dev/null
}

set_status() {
  printf '%s\n' "$1" > "$STATUS_FILE" 2>/dev/null
}

fail_quiet() {
  _msg="$1"
  _detail=""
  if [ -s "$ERR_LOG" ]; then
    _detail=$(grep -v '^[[:space:]]*$' "$ERR_LOG" | head -n 1 | tr '\r\n' '  ')
  fi
  if [ -n "$_detail" ]; then
    emit_log "MAJOR" "$TAG" "${_msg} (${_detail})"
  else
    emit_log "MAJOR" "$TAG" "$_msg"
  fi
  set_status "ERROR|${_msg}"
  # Exit 0 so Termux cleanly closes the silent connecting tab while Toast + Error Log show the issue.
  exit 0
}

# Defensive validation: the app already validates these, but never trust the command line.
case "$HOST" in ""|*[!A-Za-z0-9.:_-]*) fail_quiet "Invalid host." ;; esac
case "$PORT" in ""|*[!0-9]*) fail_quiet "Invalid port." ;; esac
case "$RUSER" in "-"|"") RUSER="-" ;; *[!A-Za-z0-9._@-]*) fail_quiet "Invalid username." ;; esac
case "$ID" in ""|*[!A-Za-z0-9_-]*) fail_quiet "Invalid connection id." ;; esac
case "$LPORT" in ""|*[!0-9]*) LPORT=0 ;; esac
case "$UIPORT" in ""|*[!0-9]*) UIPORT=0 ;; esac
case "$UIHOST" in *[!A-Za-z0-9.:_-]*) UIHOST="127.0.0.1" ;; esac
[ -n "$UIHOST" ] && [ "$UIHOST" != "-" ] || UIHOST="127.0.0.1"
case "$AUTH_MODE" in
  auto|key|password|interactive) ;;
  *) AUTH_MODE="auto" ;;
esac
case "$JUMP_HOST" in
  ""|"-") JUMP_HOST="" ;;
  *[!A-Za-z0-9._@:,/-]*) JUMP_HOST="" ;;
esac

EXTRA_OPTS_RAW="${STUDIO_REMOTE_EXTRA_OPTS:-}"
case "$EXTRA_OPTS_RAW" in
  *';'*|*'|'*|*'&'*|*'`'*|*'<'*|*'>'*|*'$'*|*'('*|*')'*) EXTRA_OPTS_RAW="" ;;
esac

set_status "CONNECTING"

cleanup_ephemeral_key() {
  case "$EXPLICIT_KEY" in
    */.vault_srv_key_*|*/.srv_key_*)
      rm -f "$EXPLICIT_KEY" 2>/dev/null || true
      ;;
  esac
}

cleanup() {
  [ -n "$ASKPASS" ] && rm -f "$ASKPASS" 2>/dev/null
  cleanup_ephemeral_key
  rm -f "$ERR_LOG" "$KEYS_FILE" 2>/dev/null
  if [ "$TRACK_PID" = "1" ]; then
    rm -f "$PID_FILE" 2>/dev/null
  fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM HUP

if [ "$RUSER" != "-" ]; then
  SSH_TARGET="$RUSER@$HOST"
else
  SSH_TARGET="$HOST"
fi

case "$HOST" in
  *:*)
    if [ "$RUSER" != "-" ]; then
      SFTP_TARGET="$RUSER@[$HOST]"
    else
      SFTP_TARGET="[$HOST]"
    fi
    ;;
  *)
    SFTP_TARGET="$SSH_TARGET"
    ;;
esac

export_proot_env >/dev/null 2>&1

# ---------------------------------------------------------------------------------------------
# OpenSSH availability (offline / LAN safe: zero network calls if ssh + sftp already exist).
# ---------------------------------------------------------------------------------------------
ensure_openssh() {
  if command -v ssh >/dev/null 2>&1 && command -v sftp >/dev/null 2>&1; then
    return 0
  fi
  emit_log "MINOR" "$TAG" "Installing OpenSSH package..."
  if ! ensure_pkgs openssh >/dev/null 2>"$ERR_LOG"; then
    fail_quiet "Failed to install OpenSSH. Check your network connection."
  fi
  command -v ssh >/dev/null 2>&1 && command -v sftp >/dev/null 2>&1 \
    || fail_quiet "OpenSSH (ssh / sftp) is not available."
}

# Detect best StrictHostKeyChecking option supported by installed OpenSSH.
HOSTKEY_CHECK_OPT="accept-new"
detect_ssh_capabilities() {
  if ! ssh -G -o StrictHostKeyChecking=accept-new localhost >/dev/null 2>&1; then
    HOSTKEY_CHECK_OPT="no"
  fi
}

# ---------------------------------------------------------------------------------------------
# Smart SSH key resolution, permission auto-fix, and ordered fallback discovery.
# ---------------------------------------------------------------------------------------------
resolve_key_path() {
  _raw="$1"
  _out=""
  case "$_raw" in
    ""|"-") printf ''; return 0 ;;
    "~/"*) _out="$HOME/${_raw#??}" ;;
    '$HOME/'*) _out="$HOME/${_raw#??????}" ;;
    /*) _out="$_raw" ;;
    *)
      if [ -f "$_raw" ]; then
        _out="$_raw"
      elif [ -f "$SSH_DIR/$_raw" ]; then
        _out="$SSH_DIR/$_raw"
      elif [ -f "$HOME/$_raw" ]; then
        _out="$HOME/$_raw"
      else
        _out="$_raw"
      fi
      ;;
  esac
  # Recover common Android typo "/data/com.termux/files/..." (missing second "/data").
  if [ ! -f "$_out" ]; then
    case "$_out" in
      /data/com.termux/files/*)
        _alt="/data/data/com.termux/files/${_out#/data/com.termux/files/}"
        [ -f "$_alt" ] && _out="$_alt"
        ;;
    esac
  fi
  # If the user selected a .pub key path, prefer its matching private key if present.
  case "$_out" in
    *.pub)
      _priv="${_out%.pub}"
      if [ -f "$_priv" ]; then
        _out="$_priv"
      fi
      ;;
  esac
  printf '%s' "$_out"
}

is_private_key_file() {
  _f="$1"
  [ -f "$_f" ] && [ -r "$_f" ] || return 1
  case "$(basename "$_f")" in
    *.pub|known_hosts|known_hosts.*|config|config.*|authorized_keys|authorized_keys.*|ctl_*|c_*|*.bak|*.old|*.tmp|*.ppk)
      return 1 ;;
  esac
  head -n 1 "$_f" 2>/dev/null | grep -q "PRIVATE KEY"
}

add_candidate_key() {
  _k="$1"
  [ -n "$_k" ] || return 0
  is_private_key_file "$_k" || return 0
  chmod 600 "$_k" 2>/dev/null || true
  if [ -f "$KEYS_FILE" ] && grep -Fxq "$_k" "$KEYS_FILE" 2>/dev/null; then
    return 0
  fi
  printf '%s\n' "$_k" >> "$KEYS_FILE"
}

EXPLICIT_KEY=$(resolve_key_path "$KEY")
BOUND_KEY_VALID=""
if [ -n "$EXPLICIT_KEY" ]; then
  if is_private_key_file "$EXPLICIT_KEY"; then
    chmod 600 "$EXPLICIT_KEY" 2>/dev/null || true
    BOUND_KEY_VALID="$EXPLICIT_KEY"
  else
    # Never hard-abort: log notice and allow password / config / agent / interactive fallback!
    emit_log "MINOR" "$TAG" "Bound SSH key not found or invalid ($EXPLICIT_KEY); trying remaining SSH auth methods"
  fi
fi

# Collects host-specific keys from ~/.ssh/config (via ssh -G) into KEYS_FILE.
discover_config_keys() {
  : > "$KEYS_FILE"
  ssh -G -p "$PORT" "$SSH_TARGET" 2>/dev/null | awk '$1 == "identityfile" { $1=""; sub(/^[ \t]+/, ""); print }' | while IFS= read -r _cfgk; do
    _rk=$(resolve_key_path "$_cfgk")
    [ -n "$_rk" ] && add_candidate_key "$_rk"
  done
}

# Collects local ~/.ssh private keys (ordered modern-first) as last-resort pubkey fallback
# when AUTH_MODE=auto and the server specifically requires publickey authentication.
discover_local_fallback_keys() {
  : > "$KEYS_FILE"
  for _std in id_ed25519 id_ed25519_sk id_ecdsa id_ecdsa_sk id_rsa id_dsa; do
    add_candidate_key "$SSH_DIR/$_std"
  done
  for _f in "$SSH_DIR"/*; do
    [ -f "$_f" ] && add_candidate_key "$_f"
  done
}

has_ssh_agent() {
  [ -n "$SSH_AUTH_SOCK" ] && [ -S "$SSH_AUTH_SOCK" ] && command -v ssh-add >/dev/null 2>&1 && ssh-add -l >/dev/null 2>&1
}

resolve_prompt_label() {
  _u="$RUSER"
  if [ "$_u" = "-" ] || [ -z "$_u" ]; then
    _u=$(ssh -G -p "$PORT" "$SSH_TARGET" 2>/dev/null | awk '$1 == "user" { print $2; exit }')
  fi
  [ -n "$_u" ] || _u="${USER:-user}"
  printf '%s@%s > ' "$_u" "$HOST"
}

# ---------------------------------------------------------------------------------------------
# SSH_ASKPASS & sshpass helpers:
# Password stays in memory only (STUDIO_REMOTE_PASS) and is never written to disk.
# ---------------------------------------------------------------------------------------------
prepare_askpass() {
  [ -n "$STUDIO_REMOTE_PASS" ] || return 1
  if [ -z "$ASKPASS" ] || [ ! -x "$ASKPASS" ]; then
    ASKPASS="$STATE_DIR/askpass_${ID}_$$.sh"
    printf '#!%s/bin/sh\nprintf "%%s\\n" "$STUDIO_REMOTE_PASS"\n' "$PREFIX_DIR" > "$ASKPASS"
    chmod 700 "$ASKPASS"
  fi
  export SSH_ASKPASS="$ASKPASS"
  export SSH_ASKPASS_REQUIRE=force
  export DISPLAY="${DISPLAY:-:0}"
  return 0
}

clear_askpass() {
  unset SSH_ASKPASS SSH_ASKPASS_REQUIRE
  if [ -n "$ASKPASS" ]; then
    rm -f "$ASKPASS" 2>/dev/null
    ASKPASS=""
  fi
}

has_sshpass() {
  [ -n "$STUDIO_REMOTE_PASS" ] && command -v sshpass >/dev/null 2>&1
}

# ---------------------------------------------------------------------------------------------
# Connection state & error classification helpers.
# ---------------------------------------------------------------------------------------------
mux_alive() {
  [ -S "$CTL" ] || return 1
  ssh -S "$CTL" -p "$PORT" -O check "$SSH_TARGET" >/dev/null 2>&1
}

wait_mux_alive() {
  _w=0
  while [ "$_w" -lt 15 ]; do
    mux_alive && return 0
    sleep 0.1 2>/dev/null || sleep 1
    _w=$((_w + 1))
  done
  return 1
}

save_meta() {
  _mode="$1"
  _key="$2"
  _legacy="$3"
  {
    printf 'MODE=%s\n' "$_mode"
    printf 'KEY=%s\n' "$_key"
    printf 'LEGACY=%s\n' "$_legacy"
    printf 'IPV4=%s\n' "$FORCE_IPV4"
  } > "$META_FILE"
  chmod 600 "$META_FILE" 2>/dev/null || true
}

start_pid_tracking() {
  TRACK_PID=1
  printf '%s\n' "$$" > "$PID_FILE"
  chmod 600 "$PID_FILE" 2>/dev/null || true
}

USE_LEGACY=0
LEGACY_HOSTKEY=""
LEGACY_PUBKEY=""
LEGACY_KEX=""
LEGACY_CIPHERS=""
FORCE_IPV4=0
SKIP_FORWARD=0
HOSTKEY_HANDLED=0

enable_legacy_opts() {
  [ "$USE_LEGACY" = "1" ] && return 1
  USE_LEGACY=1
  if ssh -G -o HostKeyAlgorithms=+ssh-rsa,ssh-dss localhost >/dev/null 2>&1; then
    LEGACY_HOSTKEY="+ssh-rsa,ssh-dss"
  elif ssh -G -o HostKeyAlgorithms=+ssh-rsa localhost >/dev/null 2>&1; then
    LEGACY_HOSTKEY="+ssh-rsa"
  fi
  if ssh -G -o PubkeyAcceptedAlgorithms=+ssh-rsa localhost >/dev/null 2>&1; then
    LEGACY_PUBKEY="+ssh-rsa"
  elif ssh -G -o PubkeyAcceptedKeyTypes=+ssh-rsa localhost >/dev/null 2>&1; then
    LEGACY_PUBKEY="+ssh-rsa"
  fi
  if ssh -G -o KexAlgorithms=+diffie-hellman-group14-sha1,diffie-hellman-group1-sha1 localhost >/dev/null 2>&1; then
    LEGACY_KEX="+diffie-hellman-group14-sha1,diffie-hellman-group1-sha1"
  elif ssh -G -o KexAlgorithms=+diffie-hellman-group14-sha1 localhost >/dev/null 2>&1; then
    LEGACY_KEX="+diffie-hellman-group14-sha1"
  fi
  if ssh -G -o Ciphers=+aes128-cbc,3des-cbc localhost >/dev/null 2>&1; then
    LEGACY_CIPHERS="+aes128-cbc,3des-cbc"
  fi
  emit_log "MINOR" "$TAG" "Enabled legacy SSH algorithm compatibility for $HOST:$PORT"
  return 0
}

can_try_ipv4_fallback() {
  [ "$FORCE_IPV4" = "1" ] && return 1
  # Don't force -4 if host is already a literal IPv4 or IPv6 address, or user forced -4/-6.
  case "$HOST" in
    *:*) return 1 ;;
    [0-9]*.[0-9]*.[0-9]*.[0-9]*) return 1 ;;
  esac
  case " $EXTRA_OPTS_RAW " in
    *" -4 "*|*" -6 "*) return 1 ;;
  esac
  return 0
}

is_network_error() {
  grep -qiE "Could not resolve hostname|Temporary failure in name resolution|Name or service not known|Connection refused|No route to host|Network is unreachable|Connection timed out|Operation timed out" "$ERR_LOG" 2>/dev/null
}

is_ipv4_recoverable_error() {
  grep -qiE "No route to host|Network is unreachable|Connection timed out|Operation timed out" "$ERR_LOG" 2>/dev/null
}

is_hostkey_changed_error() {
  grep -qiE "REMOTE HOST IDENTIFICATION HAS CHANGED|Host key verification failed" "$ERR_LOG" 2>/dev/null
}

is_legacy_algo_error() {
  grep -qiE "no matching host key type|no matching key exchange method|no matching cipher|no matching MAC|Unable to negotiate" "$ERR_LOG" 2>/dev/null
}

is_forward_error() {
  grep -qiE "Port forwarding failed|administratively prohibited|Cannot assign requested address|Address already in use|Could not request local forwarding" "$ERR_LOG" 2>/dev/null
}

is_permission_denied() {
  grep -qiE "Permission denied|Too many authentication failures" "$ERR_LOG" 2>/dev/null
}

server_accepts_pubkey() {
  grep -qiE "Permission denied \([^)]*publickey" "$ERR_LOG" 2>/dev/null
}

is_mux_or_shell_refused() {
  grep -qiE "allows sftp|sftp[- ]only|shell request failed|PTY allocation request failed|Cannot execute|not allowed|subsystem|ControlMaster|mux_client|muxserver|disabled|Connection closed by|Connection reset by peer|banner exchange" "$ERR_LOG" 2>/dev/null
}

is_sftp_only_error() {
  grep -qiE "allows sftp|sftp[- ]only|shell request failed|PTY allocation request failed|Cannot execute|subsystem" "$ERR_LOG" 2>/dev/null
}

friendly_network_reason() {
  if grep -qi "Connection refused" "$ERR_LOG" 2>/dev/null; then
    printf 'Connection refused by %s:%s' "$HOST" "$PORT"
  elif grep -qiE "timed out" "$ERR_LOG" 2>/dev/null; then
    printf 'Connection timed out reaching %s:%s' "$HOST" "$PORT"
  elif grep -qiE "Could not resolve|Name or service not known|Temporary failure" "$ERR_LOG" 2>/dev/null; then
    printf 'Could not resolve host %s' "$HOST"
  elif grep -qiE "No route to host|Network is unreachable" "$ERR_LOG" 2>/dev/null; then
    printf 'Host %s is unreachable on this network' "$HOST"
  else
    printf 'Unable to reach %s:%s' "$HOST" "$PORT"
  fi
}

handle_hostkey_changed() {
  [ "$HOSTKEY_HANDLED" = "1" ] && return 1
  HOSTKEY_HANDLED=1
  emit_log "MEDIUM" "$TAG" "SSH host key changed for $HOST:$PORT"
  set_status "INTERACTIVE"
  printf '\033[2J\033[H'
  printf 'Host key for %s:%s has changed. Refresh known_hosts and continue? [y/N]: ' "$HOST" "$PORT" >/dev/tty 2>/dev/null \
    || printf 'Host key for %s:%s has changed. Refresh known_hosts and continue? [y/N]: ' "$HOST" "$PORT"
  read -r _ans </dev/tty 2>/dev/null || read -r _ans
  case "$_ans" in
    y|Y|yes|YES)
      ssh-keygen -R "[$HOST]:$PORT" >/dev/null 2>&1 || true
      ssh-keygen -R "$HOST" >/dev/null 2>&1 || true
      set_status "CONNECTING"
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

# Returns: 0 = should retry after adapting, 1 = keep trying next auth method, 2 = fatal network error
inspect_error() {
  if is_ipv4_recoverable_error && can_try_ipv4_fallback; then
    FORCE_IPV4=1
    emit_log "MINOR" "$TAG" "Retrying $HOST:$PORT over IPv4 (-4)"
    return 0
  fi
  if is_network_error; then
    return 2
  fi
  if is_hostkey_changed_error; then
    handle_hostkey_changed && return 0
    return 2
  fi
  if is_legacy_algo_error; then
    enable_legacy_opts && return 0
  fi
  if [ "$LPORT" -gt 0 ] && [ "$SKIP_FORWARD" != "1" ] && is_forward_error; then
    SKIP_FORWARD=1
    emit_log "MEDIUM" "$TAG" "Server refused WebUI port forwarding on $HOST:$PORT; continuing without tunnel"
    emit_toast "Server refused port forwarding; connected without WebUI tunnel"
    return 0
  fi
  return 1
}

# ---------------------------------------------------------------------------------------------
# Low-level OpenSSH probes (multiplexed SSH master and direct SFTP subsystem).
# Modes:
#   batch          - BatchMode=yes with explicit key (-i key -o IdentitiesOnly=yes)
#   batch-agent    - BatchMode=yes allowing ssh-agent / ~/.ssh/config keys
#   askpass        - SSH_ASKPASS with explicit key (key passphrase or pubkey+password MFA)
#   askpass-pwonly - SSH_ASKPASS with password + keyboard-interactive
#   sshpass-pwonly - sshpass -e with password + keyboard-interactive
#   interactive    - Full interactive PTY (allows bound key OR default/agent/password/2FA)
# ---------------------------------------------------------------------------------------------
try_ssh_mux() {
  _mode="$1"
  _key="$2"
  rm -f "$CTL" 2>/dev/null
  : > "$ERR_LOG"

  set -- -M -S "$CTL" -fN -p "$PORT" \
    -o ConnectTimeout=10 \
    -o ServerAliveInterval=30 \
    -o ServerAliveCountMax=3 \
    -o "StrictHostKeyChecking=$HOSTKEY_CHECK_OPT"

  [ "$FORCE_IPV4" = "1" ] && set -- "$@" -4
  [ -n "$JUMP_HOST" ] && set -- "$@" -o "ProxyJump=$JUMP_HOST"

  # Append user-configured extra SSH options (already validated against shell metacharacters).
  if [ -n "$EXTRA_OPTS_RAW" ]; then
    # shellcheck disable=SC2086
    set -- "$@" $EXTRA_OPTS_RAW
  fi

  case "$_mode" in
    batch)
      clear_askpass
      set -- "$@" -o BatchMode=yes
      ;;
    batch-agent)
      clear_askpass
      set -- "$@" -o BatchMode=yes -o PubkeyAuthentication=yes
      ;;
    askpass)
      prepare_askpass || return 1
      set -- "$@" -o NumberOfPasswordPrompts=1
      ;;
    askpass-pwonly)
      prepare_askpass || return 1
      set -- "$@" -o PubkeyAuthentication=no -o PreferredAuthentications=password,keyboard-interactive -o NumberOfPasswordPrompts=1
      ;;
    sshpass-pwonly)
      clear_askpass
      has_sshpass || return 1
      set -- "$@" -o PubkeyAuthentication=no -o PreferredAuthentications=password,keyboard-interactive -o NumberOfPasswordPrompts=1
      ;;
    interactive)
      clear_askpass
      set -- "$@" -o NumberOfPasswordPrompts=3
      if [ "$AUTH_MODE" = "password" ]; then
        set -- "$@" -o PubkeyAuthentication=no -o PreferredAuthentications=password,keyboard-interactive
      fi
      ;;
  esac

  if [ -n "$_key" ] && [ "$_key" != "-" ]; then
    set -- "$@" -i "$_key" -o IdentitiesOnly=yes
  elif [ "$_mode" = "askpass-pwonly" ] || [ "$_mode" = "sshpass-pwonly" ]; then
    set -- "$@" -o IdentitiesOnly=yes -o PubkeyAuthentication=no
  fi

  if [ "$USE_LEGACY" = "1" ]; then
    [ -n "$LEGACY_HOSTKEY" ] && set -- "$@" -o "HostKeyAlgorithms=$LEGACY_HOSTKEY"
    [ -n "$LEGACY_PUBKEY" ] && set -- "$@" -o "PubkeyAcceptedAlgorithms=$LEGACY_PUBKEY"
    [ -n "$LEGACY_KEX" ] && set -- "$@" -o "KexAlgorithms=$LEGACY_KEX"
    [ -n "$LEGACY_CIPHERS" ] && set -- "$@" -o "Ciphers=$LEGACY_CIPHERS"
  fi

  if [ "$LPORT" -gt 0 ] && [ "$UIPORT" -gt 0 ] && [ "$SKIP_FORWARD" != "1" ]; then
    set -- "$@" -L "127.0.0.1:$LPORT:$UIHOST:$UIPORT" -o ExitOnForwardFailure=yes
  fi

  set -- "$@" "$SSH_TARGET"

  if [ "$_mode" = "interactive" ]; then
    if ssh "$@" 2>"$ERR_LOG"; then
      if wait_mux_alive; then
        return 0
      fi
    fi
  elif [ "$_mode" = "sshpass-pwonly" ]; then
    if SSHPASS="$STUDIO_REMOTE_PASS" sshpass -e ssh -n "$@" </dev/null 2>"$ERR_LOG"; then
      if wait_mux_alive; then
        return 0
      fi
    fi
  else
    if ssh -n "$@" </dev/null 2>"$ERR_LOG"; then
      if wait_mux_alive; then
        return 0
      fi
    fi
  fi
  rm -f "$CTL" 2>/dev/null
  return 1
}

try_sftp_probe() {
  _mode="$1"
  _key="$2"
  : > "$ERR_LOG"

  set -- -b /dev/null \
    -o "Port=$PORT" \
    -o ConnectTimeout=10 \
    -o "StrictHostKeyChecking=$HOSTKEY_CHECK_OPT"

  [ "$FORCE_IPV4" = "1" ] && set -- "$@" -4
  [ -n "$JUMP_HOST" ] && set -- "$@" -o "ProxyJump=$JUMP_HOST"

  case "$_mode" in
    batch)
      clear_askpass
      set -- "$@" -o BatchMode=yes
      ;;
    batch-agent)
      clear_askpass
      set -- "$@" -o BatchMode=yes -o PubkeyAuthentication=yes
      ;;
    askpass)
      prepare_askpass || return 1
      set -- "$@" -o NumberOfPasswordPrompts=1
      ;;
    askpass-pwonly)
      prepare_askpass || return 1
      set -- "$@" -o PubkeyAuthentication=no -o PreferredAuthentications=password,keyboard-interactive -o NumberOfPasswordPrompts=1
      ;;
    sshpass-pwonly)
      clear_askpass
      has_sshpass || return 1
      set -- "$@" -o PubkeyAuthentication=no -o PreferredAuthentications=password,keyboard-interactive -o NumberOfPasswordPrompts=1
      ;;
  esac

  if [ -n "$_key" ] && [ "$_key" != "-" ]; then
    set -- "$@" -i "$_key" -o IdentitiesOnly=yes
  elif [ "$_mode" = "askpass-pwonly" ] || [ "$_mode" = "sshpass-pwonly" ]; then
    set -- "$@" -o IdentitiesOnly=yes -o PubkeyAuthentication=no
  fi

  if [ "$USE_LEGACY" = "1" ]; then
    [ -n "$LEGACY_HOSTKEY" ] && set -- "$@" -o "HostKeyAlgorithms=$LEGACY_HOSTKEY"
    [ -n "$LEGACY_PUBKEY" ] && set -- "$@" -o "PubkeyAcceptedAlgorithms=$LEGACY_PUBKEY"
    [ -n "$LEGACY_KEX" ] && set -- "$@" -o "KexAlgorithms=$LEGACY_KEX"
    [ -n "$LEGACY_CIPHERS" ] && set -- "$@" -o "Ciphers=$LEGACY_CIPHERS"
  fi

  set -- "$@" "$SFTP_TARGET"
  if [ "$_mode" = "sshpass-pwonly" ]; then
    SSHPASS="$STUDIO_REMOTE_PASS" sshpass -e sftp "$@" </dev/null >/dev/null 2>"$ERR_LOG"
  else
    sftp "$@" </dev/null >/dev/null 2>"$ERR_LOG"
  fi
}

# ---------------------------------------------------------------------------------------------
# Custom interactive SFTP frontend:
# - Replaces "sftp> " with "<user>@<host> > " using GNU bash readline editing & history.
# - Keeps sftp stdout attached to the real PTY (line-buffered, zero pipe buffering).
# - Routes sftp stderr silently to Error Log + Toast notifications (never dumped in terminal).
# ---------------------------------------------------------------------------------------------
run_custom_sftp() {
  _prompt_label=$(resolve_prompt_label)
  _bash_bin="$PREFIX_DIR/bin/bash"
  if [ ! -x "$_bash_bin" ]; then
    set_status "READY"
    printf '\033[2J\033[H'
    sftp -q "$@"
    return $?
  fi

  "$_bash_bin" -c '
    PROMPT_LABEL="$1"
    STATE_DIR="$2"
    ID="$3"
    STATUS_FILE="$4"
    ERR_EVENTS="$5"
    TOAST_EVENTS="$6"
    PREFIX_DIR="$7"
    shift 7

    IN_FIFO="$STATE_DIR/in_${ID}_$$"
    SYNC_FIFO="$STATE_DIR/sync_${ID}_$$"
    ERR_FIFO="$STATE_DIR/err_${ID}_$$"
    rm -f "$IN_FIFO" "$SYNC_FIFO" "$ERR_FIFO" 2>/dev/null
    mkfifo -m 600 "$IN_FIFO" "$SYNC_FIFO" "$ERR_FIFO" || exit 1

    SFTP_WRAP_PID=""
    ERR_MON_PID=""

    sftp_cleanup() {
      exec 3>&- 2>/dev/null || true
      exec 4<&- 2>/dev/null || true
      [ -n "$SFTP_WRAP_PID" ] && kill "$SFTP_WRAP_PID" 2>/dev/null || true
      [ -n "$ERR_MON_PID" ] && kill "$ERR_MON_PID" 2>/dev/null || true
      rm -f "$IN_FIFO" "$SYNC_FIFO" "$ERR_FIFO" 2>/dev/null || true
    }
    trap sftp_cleanup EXIT
    trap "exit 130" TERM HUP

    (
      while IFS= read -r _eline; do
        _clean=$(printf "%s" "$_eline" | tr "\r\n" "  " | sed "s/^[[:space:]]*//; s/[[:space:]]*$//")
        [ -n "$_clean" ] || continue
        case "$_clean" in
          "Connected to "*|"sftp>"|"sftp> "*|"Warning: Permanently added "*) continue ;;
        esac
        _sev="MEDIUM"
        case "$_clean" in
          *[Cc]onnection\ closed*|*[Bb]roken\ pipe*|*[Cc]onnection\ reset*|*[Cc]onnection\ refused*|*[Tt]imed\ out*|*[Pp]ermission\ denied\ \(publickey*)
            _sev="MAJOR" ;;
          *[Ii]nvalid\ command*|*[Ww]arning*)
            _sev="MINOR" ;;
        esac
        printf "%s000|%s|sftp|%s\n" "$(date +%s 2>/dev/null || echo 0)" "$_sev" "$_clean" >> "$ERR_EVENTS" 2>/dev/null
        printf "%s\n" "$_clean" >> "$TOAST_EVENTS" 2>/dev/null
      done < "$ERR_FIFO"
    ) &
    ERR_MON_PID=$!

    (
      SHELL="$PREFIX_DIR/bin/sh" sftp -q "$@" <"$IN_FIFO" 2>"$ERR_FIFO"
      _rc=$?
      printf "EOF:%s\n" "$_rc" >"$SYNC_FIFO" 2>/dev/null
    ) &
    SFTP_WRAP_PID=$!

    exec 3>"$IN_FIFO"
    exec 4<>"$SYNC_FIFO"

    # Wait for sftp to initialize cleanly before hiding the Loading... overlay.
    printf "!echo OK >\"%s\"\n" "$SYNC_FIFO" >&3
    IFS= read -r _init_sig <&4
    case "$_init_sig" in
      OK)
        printf "READY\n" > "$STATUS_FILE" 2>/dev/null
        printf "\033[2J\033[H"
        ;;
      EOF:*)
        _erc="${_init_sig#EOF:}"
        exit "${_erc:-1}"
        ;;
      *)
        exit 1
        ;;
    esac

    trap "echo" INT
    while :; do
      IFS= read -e -r -p "$PROMPT_LABEL" _cmd
      _rstat=$?
      if [ "$_rstat" -ne 0 ]; then
        printf "bye\n" >&3 2>/dev/null || true
        printf "\n"
        break
      fi
      _trimmed="${_cmd#"${_cmd%%[![:space:]]*}"}"
      _trimmed="${_trimmed%"${_trimmed##*[![:space:]]}"}"
      [ -n "$_trimmed" ] || continue
      history -s -- "$_cmd"
      case "$_trimmed" in
        bye|exit|quit)
          printf "bye\n" >&3 2>/dev/null || true
          break
          ;;
        clear|cls)
          printf "\033[2J\033[H"
          continue
          ;;
        !*)
          _local="${_trimmed#!}"
          if [ -n "$_local" ]; then
            "$PREFIX_DIR/bin/sh" -c "$_local"
          else
            "$PREFIX_DIR/bin/bash"
          fi
          continue
          ;;
      esac
      printf "%s\n!echo OK >\"%s\"\n" "$_cmd" "$SYNC_FIFO" >&3
      IFS= read -r _sig <&4
      case "$_sig" in
        OK) ;;
        EOF:*)
          _erc="${_sig#EOF:}"
          [ "${_erc:-0}" != "0" ] && exit "$_erc"
          break
          ;;
        *)
          break
          ;;
      esac
    done
    exit 0
  ' _ "$_prompt_label" "$STATE_DIR" "$ID" "$STATUS_FILE" "$ERR_EVENTS" "$TOAST_EVENTS" "$PREFIX_DIR" "$@"
}

run_direct_sftp() {
  _key="$1"
  _use_askpass="$2"
  start_pid_tracking
  if [ "$_use_askpass" = "1" ]; then
    prepare_askpass || true
  else
    clear_askpass
    unset STUDIO_REMOTE_PASS
  fi

  set -- -o "Port=$PORT" \
    -o ServerAliveInterval=30 \
    -o ServerAliveCountMax=3 \
    -o "StrictHostKeyChecking=$HOSTKEY_CHECK_OPT"

  [ "$FORCE_IPV4" = "1" ] && set -- "$@" -4
  [ -n "$JUMP_HOST" ] && set -- "$@" -o "ProxyJump=$JUMP_HOST"

  if [ -n "$_key" ] && [ "$_key" != "-" ]; then
    set -- "$@" -i "$_key" -o IdentitiesOnly=yes
  elif [ "$AUTH_MODE" = "password" ]; then
    set -- "$@" -o IdentitiesOnly=yes -o PubkeyAuthentication=no
  fi

  if [ "$USE_LEGACY" = "1" ]; then
    [ -n "$LEGACY_HOSTKEY" ] && set -- "$@" -o "HostKeyAlgorithms=$LEGACY_HOSTKEY"
    [ -n "$LEGACY_PUBKEY" ] && set -- "$@" -o "PubkeyAcceptedAlgorithms=$LEGACY_PUBKEY"
    [ -n "$LEGACY_KEX" ] && set -- "$@" -o "KexAlgorithms=$LEGACY_KEX"
    [ -n "$LEGACY_CIPHERS" ] && set -- "$@" -o "Ciphers=$LEGACY_CIPHERS"
  fi

  set -- "$@" "$SFTP_TARGET"
  run_custom_sftp "$@"
  _rc=$?
  clear_askpass
  unset STUDIO_REMOTE_PASS
  if [ "$_rc" -ne 0 ] && [ "$_rc" -ne 130 ]; then
    fail_quiet "SFTP connection to $HOST:$PORT ended unexpectedly."
  fi
  return 0
}

run_direct_ssh() {
  _key="$1"
  _use_askpass="$2"
  start_pid_tracking
  if [ "$_use_askpass" = "1" ] && [ -n "$STUDIO_REMOTE_PASS" ]; then
    prepare_askpass || true
  else
    clear_askpass
    unset STUDIO_REMOTE_PASS
  fi

  set -- -p "$PORT" \
    -o ConnectTimeout=12 \
    -o ServerAliveInterval=30 \
    -o ServerAliveCountMax=3 \
    -o "StrictHostKeyChecking=$HOSTKEY_CHECK_OPT"

  [ "$FORCE_IPV4" = "1" ] && set -- "$@" -4
  [ -n "$JUMP_HOST" ] && set -- "$@" -o "ProxyJump=$JUMP_HOST"

  if [ -n "$EXTRA_OPTS_RAW" ]; then
    # shellcheck disable=SC2086
    set -- "$@" $EXTRA_OPTS_RAW
  fi

  if [ -n "$_key" ] && [ "$_key" != "-" ]; then
    set -- "$@" -i "$_key" -o IdentitiesOnly=yes
  elif [ "$AUTH_MODE" = "password" ]; then
    set -- "$@" -o IdentitiesOnly=yes -o PubkeyAuthentication=no -o PreferredAuthentications=password,keyboard-interactive
  fi

  if [ "$USE_LEGACY" = "1" ]; then
    [ -n "$LEGACY_HOSTKEY" ] && set -- "$@" -o "HostKeyAlgorithms=$LEGACY_HOSTKEY"
    [ -n "$LEGACY_PUBKEY" ] && set -- "$@" -o "PubkeyAcceptedAlgorithms=$LEGACY_PUBKEY"
    [ -n "$LEGACY_KEX" ] && set -- "$@" -o "KexAlgorithms=$LEGACY_KEX"
    [ -n "$LEGACY_CIPHERS" ] && set -- "$@" -o "Ciphers=$LEGACY_CIPHERS"
  fi

  if [ "$LPORT" -gt 0 ] && [ "$UIPORT" -gt 0 ] && [ "$SKIP_FORWARD" != "1" ]; then
    set -- "$@" -L "127.0.0.1:$LPORT:$UIHOST:$UIPORT"
  fi

  set -- "$@" -t "$SSH_TARGET"
  set_status "READY"
  printf '\033[2J\033[H'
  if [ "$_use_askpass" = "2" ] && has_sshpass; then
    SSHPASS="$STUDIO_REMOTE_PASS" sshpass -e ssh "$@"
    _rc=$?
  else
    ssh "$@"
    _rc=$?
  fi
  clear_askpass
  unset STUDIO_REMOTE_PASS
  if [ "$_rc" -ne 0 ] && [ "$_rc" -ne 130 ]; then
    emit_log "MAJOR" "ssh" "SSH session to $SSH_TARGET:$PORT ended (exit $_rc)"
    emit_toast "SSH connection to $HOST:$PORT closed (code $_rc)"
  fi
  return 0
}

# ---------------------------------------------------------------------------------------------
# Universal OpenSSH Connection Cascade (tries ALL viable methods before giving up).
# Sets: CONN_MODE (mux | direct-sftp | direct-ssh), WINNING_KEY, DIRECT_USE_ASKPASS
# ---------------------------------------------------------------------------------------------
CONN_MODE=""
WINNING_KEY=""
DIRECT_USE_ASKPASS=0

establish_openssh() {
  _prefer_files="$1"
  detect_ssh_capabilities

  # Load previously detected compatibility flags if any.
  if [ -f "$META_FILE" ]; then
    grep -q '^LEGACY=1$' "$META_FILE" 2>/dev/null && enable_legacy_opts >/dev/null 2>&1 || true
    grep -q '^IPV4=1$' "$META_FILE" 2>/dev/null && FORCE_IPV4=1
  fi

  # Explicit interactive mode skips non-interactive probes so 2FA / TOTP / FIDO2 prompts immediately.
  if [ "$AUTH_MODE" = "interactive" ]; then
    CONN_MODE="direct-ssh"
    [ "$_prefer_files" = "1" ] && CONN_MODE="direct-sftp"
    WINNING_KEY="$BOUND_KEY_VALID"
    DIRECT_USE_ASKPASS=0
    return 0
  fi

  # Outer retry loop allows automatic adaptation (IPv4 / host key refresh / legacy algorithms / no forward).
  _pass=0
  while [ "$_pass" -lt 4 ]; do
    _pass=$((_pass + 1))
    _adapt_retry=0
    _saw_pubkey_required=0
    _saw_mux_refused=0

    # --- Phase 1: Bound per-server key ONLY first (never sprays unrelated keys) ---
    if [ -n "$BOUND_KEY_VALID" ] && [ "$AUTH_MODE" != "password" ]; then
      if try_ssh_mux batch "$BOUND_KEY_VALID"; then
        CONN_MODE="mux"
        WINNING_KEY="$BOUND_KEY_VALID"
        return 0
      fi
      inspect_error
      _ir=$?
      [ "$_ir" = "2" ] && fail_quiet "$(friendly_network_reason)"
      [ "$_ir" = "0" ] && continue
      is_mux_or_shell_refused && _saw_mux_refused=1

      if [ -n "$STUDIO_REMOTE_PASS" ]; then
        if try_ssh_mux askpass "$BOUND_KEY_VALID"; then
          CONN_MODE="mux"
          WINNING_KEY="$BOUND_KEY_VALID"
          return 0
        fi
        inspect_error
        _ir=$?
        [ "$_ir" = "2" ] && fail_quiet "$(friendly_network_reason)"
        [ "$_ir" = "0" ] && continue
        is_mux_or_shell_refused && _saw_mux_refused=1
      fi

      if try_sftp_probe batch "$BOUND_KEY_VALID"; then
        CONN_MODE="direct-sftp"
        WINNING_KEY="$BOUND_KEY_VALID"
        return 0
      fi
      if [ -n "$STUDIO_REMOTE_PASS" ] && try_sftp_probe askpass "$BOUND_KEY_VALID"; then
        CONN_MODE="direct-sftp"
        WINNING_KEY="$BOUND_KEY_VALID"
        DIRECT_USE_ASKPASS=1
        return 0
      fi
    fi

    # --- Phase 2: Saved password / keyboard-interactive (SSH_ASKPASS + sshpass fallback) ---
    if [ -n "$STUDIO_REMOTE_PASS" ] && [ "$AUTH_MODE" != "key" ]; then
      if try_ssh_mux askpass-pwonly -; then
        CONN_MODE="mux"
        WINNING_KEY=""
        return 0
      fi
      inspect_error
      _ir=$?
      [ "$_ir" = "2" ] && fail_quiet "$(friendly_network_reason)"
      [ "$_ir" = "0" ] && continue
      server_accepts_pubkey && _saw_pubkey_required=1
      is_mux_or_shell_refused && _saw_mux_refused=1

      if has_sshpass; then
        if try_ssh_mux sshpass-pwonly -; then
          CONN_MODE="mux"
          WINNING_KEY=""
          return 0
        fi
        inspect_error
        _ir=$?
        [ "$_ir" = "2" ] && fail_quiet "$(friendly_network_reason)"
        [ "$_ir" = "0" ] && continue
        server_accepts_pubkey && _saw_pubkey_required=1
        is_mux_or_shell_refused && _saw_mux_refused=1
      fi

      if try_sftp_probe askpass-pwonly -; then
        CONN_MODE="direct-sftp"
        WINNING_KEY=""
        DIRECT_USE_ASKPASS=1
        return 0
      fi
      if has_sshpass && try_sftp_probe sshpass-pwonly -; then
        CONN_MODE="direct-sftp"
        WINNING_KEY=""
        DIRECT_USE_ASKPASS=1
        return 0
      fi
      clear_askpass
    fi

    # --- Phase 3: ~/.ssh/config IdentityFile & active ssh-agent (auto or key mode) ---
    if [ "$AUTH_MODE" != "password" ]; then
      if has_ssh_agent; then
        if try_ssh_mux batch-agent -; then
          CONN_MODE="mux"
          WINNING_KEY=""
          return 0
        fi
        inspect_error
        _ir=$?
        [ "$_ir" = "2" ] && fail_quiet "$(friendly_network_reason)"
        [ "$_ir" = "0" ] && continue
        server_accepts_pubkey && _saw_pubkey_required=1
        is_mux_or_shell_refused && _saw_mux_refused=1
      fi

      discover_config_keys
      if [ -s "$KEYS_FILE" ]; then
        while IFS= read -r _cand; do
          [ -n "$_cand" ] || continue
          [ "$_cand" = "$BOUND_KEY_VALID" ] && continue
          if try_ssh_mux batch "$_cand"; then
            CONN_MODE="mux"
            WINNING_KEY="$_cand"
            return 0
          fi
          inspect_error
          _ir=$?
          [ "$_ir" = "2" ] && fail_quiet "$(friendly_network_reason)"
          if [ "$_ir" = "0" ]; then _adapt_retry=1; break; fi
          server_accepts_pubkey && _saw_pubkey_required=1
          is_mux_or_shell_refused && _saw_mux_refused=1

          if [ -n "$STUDIO_REMOTE_PASS" ] && try_ssh_mux askpass "$_cand"; then
            CONN_MODE="mux"
            WINNING_KEY="$_cand"
            return 0
          fi
          if try_sftp_probe batch "$_cand"; then
            CONN_MODE="direct-sftp"
            WINNING_KEY="$_cand"
            return 0
          fi
        done < "$KEYS_FILE"
        [ "$_adapt_retry" = "1" ] && continue
      fi
    fi

    # --- Phase 4: Local ~/.ssh key fallback (ONLY in auto mode when no explicit key worked
    #     and the server requires publickey authentication) ---
    if [ "$AUTH_MODE" = "auto" ] && [ -z "$BOUND_KEY_VALID" ] && { [ "$_saw_pubkey_required" = "1" ] || [ -z "$STUDIO_REMOTE_PASS" ]; }; then
      discover_local_fallback_keys
      if [ -s "$KEYS_FILE" ]; then
        while IFS= read -r _cand; do
          [ -n "$_cand" ] || continue
          if try_ssh_mux batch "$_cand"; then
            CONN_MODE="mux"
            WINNING_KEY="$_cand"
            return 0
          fi
          inspect_error
          _ir=$?
          [ "$_ir" = "2" ] && fail_quiet "$(friendly_network_reason)"
          if [ "$_ir" = "0" ]; then _adapt_retry=1; break; fi
          is_mux_or_shell_refused && _saw_mux_refused=1

          if [ -n "$STUDIO_REMOTE_PASS" ] && try_ssh_mux askpass "$_cand"; then
            CONN_MODE="mux"
            WINNING_KEY="$_cand"
            return 0
          fi
          if try_sftp_probe batch "$_cand"; then
            CONN_MODE="direct-sftp"
            WINNING_KEY="$_cand"
            return 0
          fi
        done < "$KEYS_FILE"
        [ "$_adapt_retry" = "1" ] && continue
      fi
    fi

    # --- Phase 5: No-ControlMaster direct fallback + interactive PTY auth ---
    clear_askpass
    _int_key="-"
    [ -n "$BOUND_KEY_VALID" ] && _int_key="$BOUND_KEY_VALID"

    # If ControlMaster (-M -fN) was refused (e.g. Windows OpenSSH, Tailscale SSH, Dropbear,
    # restricted bastion), go straight to direct SSH/SFTP preserving saved password/key!
    if [ "$_saw_mux_refused" = "1" ]; then
      if [ "$_prefer_files" = "1" ] || is_sftp_only_error; then
        emit_log "MINOR" "$TAG" "Multiplexing refused on $HOST:$PORT; using direct SFTP"
        CONN_MODE="direct-sftp"
        [ "$_int_key" != "-" ] && WINNING_KEY="$_int_key"
        [ -n "$STUDIO_REMOTE_PASS" ] && DIRECT_USE_ASKPASS=1
        return 0
      fi
      emit_log "MINOR" "$TAG" "Multiplexing refused on $HOST:$PORT; using direct SSH"
      CONN_MODE="direct-ssh"
      [ "$_int_key" != "-" ] && WINNING_KEY="$_int_key"
      if [ -n "$STUDIO_REMOTE_PASS" ]; then
        if has_sshpass; then
          DIRECT_USE_ASKPASS=2
        else
          DIRECT_USE_ASKPASS=1
        fi
      fi
      return 0
    fi

    # Final interactive attempt (handles passphrase, manual password, 2FA/TOTP, FIDO2, keyboard-interactive).
    set_status "INTERACTIVE"
    printf '\033[2J\033[H'
    if try_ssh_mux interactive "$_int_key"; then
      set_status "CONNECTING"
      CONN_MODE="mux"
      [ "$_int_key" != "-" ] && WINNING_KEY="$_int_key"
      return 0
    fi
    inspect_error
    _ir=$?
    [ "$_ir" = "2" ] && fail_quiet "$(friendly_network_reason)"
    if [ "$_ir" = "0" ]; then continue; fi

    if is_permission_denied; then
      fail_quiet "Authentication failed for $SSH_TARGET:$PORT after trying all methods. Check username, key or password."
    fi

    if [ "$_prefer_files" = "1" ] || is_sftp_only_error; then
      emit_log "MINOR" "$TAG" "Falling back to direct SFTP for $HOST:$PORT"
      CONN_MODE="direct-sftp"
      [ "$_int_key" != "-" ] && WINNING_KEY="$_int_key"
      return 0
    fi

    emit_log "MINOR" "$TAG" "Falling back to direct OpenSSH for $HOST:$PORT"
    CONN_MODE="direct-ssh"
    [ "$_int_key" != "-" ] && WINNING_KEY="$_int_key"
    return 0
  done

  fail_quiet "Could not connect to $SSH_TARGET:$PORT after trying all SSH methods."
}

# Check whether an already-open multiplexed master permits a shell or is SFTP-only.
mux_is_sftp_only() {
  : > "$ERR_LOG"
  if ssh -S "$CTL" -p "$PORT" -o BatchMode=yes -o ConnectTimeout=5 "$SSH_TARGET" "exit 0" </dev/null >"$ERR_LOG" 2>&1; then
    return 1
  fi
  if is_sftp_only_error; then
    return 0
  fi
  return 1
}

launch_openssh() {
  _prefer_files="$1"
  ensure_openssh

  if mux_alive; then
    CONN_MODE="mux"
  else
    establish_openssh "$_prefer_files"
    save_meta "$CONN_MODE" "$WINNING_KEY" "$USE_LEGACY"
  fi

  case "$CONN_MODE" in
    mux)
      clear_askpass
      cleanup_ephemeral_key
      unset STUDIO_REMOTE_PASS
      if [ "$_prefer_files" = "1" ]; then
        run_custom_sftp -o "ControlPath=$CTL" -o ControlMaster=no -o "Port=$PORT" "$SFTP_TARGET"
        _rc=$?
        if [ "$_rc" -ne 0 ] && [ "$_rc" -ne 130 ]; then
          fail_quiet "SFTP session to $HOST:$PORT ended unexpectedly."
        fi
        exit 0
      fi
      if mux_is_sftp_only; then
        emit_log "MINOR" "$TAG" "$HOST:$PORT is SFTP-only; opened SFTP prompt"
        run_custom_sftp -o "ControlPath=$CTL" -o ControlMaster=no -o "Port=$PORT" "$SFTP_TARGET"
        _rc=$?
        if [ "$_rc" -ne 0 ] && [ "$_rc" -ne 130 ]; then
          fail_quiet "SFTP session to $HOST:$PORT ended unexpectedly."
        fi
        exit 0
      fi
      set_status "READY"
      printf '\033[2J\033[H'
      ssh -S "$CTL" -p "$PORT" -t "$SSH_TARGET"
      _rc=$?
      if [ "$_rc" -ne 0 ] && [ "$_rc" -ne 130 ]; then
        emit_log "MAJOR" "ssh" "Remote shell on $HOST:$PORT closed (exit $_rc)"
        emit_toast "Remote shell on $HOST:$PORT closed (code $_rc)"
      fi
      exit 0
      ;;

    direct-sftp)
      run_direct_sftp "$WINNING_KEY" "$DIRECT_USE_ASKPASS"
      exit 0
      ;;

    direct-ssh)
      run_direct_ssh "$WINNING_KEY" "$DIRECT_USE_ASKPASS"
      exit 0
      ;;

    *)
      fail_quiet "Unexpected connection mode: $CONN_MODE"
      ;;
  esac
}

# ---------------------------------------------------------------------------------------------
# Actions
# ---------------------------------------------------------------------------------------------
case "$ACTION" in
  connect-sftp)
    launch_openssh 0
    ;;

  connect-sftp-files)
    launch_openssh 1
    ;;

  shell-sftp)
    ensure_openssh
    if mux_alive; then
      clear_askpass
      unset STUDIO_REMOTE_PASS
      set_status "READY"
      printf '\033[2J\033[H'
      exec ssh -S "$CTL" -p "$PORT" -t "$SSH_TARGET"
    fi
    launch_openssh 0
    ;;

  files-sftp)
    ensure_openssh
    if mux_alive; then
      clear_askpass
      unset STUDIO_REMOTE_PASS
      run_custom_sftp -o "ControlPath=$CTL" -o ControlMaster=no -o "Port=$PORT" "$SFTP_TARGET"
      exit 0
    fi
    launch_openssh 1
    ;;

  connect-ftp|files-ftp)
    if ! command -v lftp >/dev/null 2>&1; then
      if ! ensure_pkgs lftp ca-certificates >/dev/null 2>"$ERR_LOG"; then
        fail_quiet "Failed to install lftp for FTP connection."
      fi
    fi
    PW="$STUDIO_REMOTE_PASS"
    unset STUDIO_REMOTE_PASS
    if [ -z "$PW" ]; then
      set_status "INTERACTIVE"
      printf '\033[2J\033[H'
      printf 'Password for %s@%s (leave empty for anonymous): ' "$RUSER" "$HOST"
      stty -echo 2>/dev/null
      read -r PW
      stty echo 2>/dev/null
      printf '\n'
      set_status "CONNECTING"
    fi

    LFTP_OPTS="set net:max-retries 1; set net:timeout 15; set ssl:verify-certificate no; set cmd:prompt '${RUSER}@${HOST} > '"
    if ! lftp -u "$RUSER,$PW" -e "$LFTP_OPTS; cls -1; bye" "ftp://$HOST:$PORT" >/dev/null 2>"$ERR_LOG"; then
      PW=""
      fail_quiet "FTP login failed for $RUSER@$HOST:$PORT. Check credentials."
    fi

    STATE_FILE="$STATE_DIR/$ID.ftp"
    printf '%s\n' "$$" > "$STATE_FILE"
    chmod 600 "$STATE_FILE" 2>/dev/null
    trap 'rm -f "$STATE_FILE"; cleanup' EXIT

    set_status "READY"
    printf '\033[2J\033[H'
    lftp -u "$RUSER,$PW" -e "$LFTP_OPTS" "ftp://$HOST:$PORT"
    _rc=$?
    PW=""
    if [ "$_rc" -ne 0 ] && [ "$_rc" -ne 130 ]; then
      emit_log "MAJOR" "ftp" "FTP session to $HOST:$PORT closed (exit $_rc)"
      emit_toast "FTP connection to $HOST:$PORT closed (code $_rc)"
    fi
    exit 0
    ;;

  *)
    fail_quiet "Unknown connection action: $ACTION"
    ;;
esac
