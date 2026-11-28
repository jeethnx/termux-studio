#!/data/data/com.termux/files/usr/bin/sh
# adb-bridge: Termux Studio Adaptive Wired & Native ADB Functions Bridge CLI
# Works natively in Termux, Debian, Ubuntu, and Alpine.
if [ -z "$BASH_VERSION" ]; then
  if [ -z "$STUDIO_ENV" ] && [ -x /data/data/com.termux/files/usr/bin/bash ]; then exec /data/data/com.termux/files/usr/bin/bash "$0" "$@"; fi
  if command -v bash >/dev/null 2>&1; then exec bash "$0" "$@"; fi
fi

TMP_DIR="${PREFIX:-/data/data/com.termux/files/usr}/tmp"
[ -r "$TMP_DIR/.vault_port" ] || TMP_DIR="/tmp"
PORT_FILE="$TMP_DIR/.vault_port"
TOKEN_FILE="$TMP_DIR/.studio_bridge_token"

die() { echo "adb-bridge: $*" >&2; exit 1; }
b64() { printf '%s' "$1" | base64 | tr -d '\n'; }

if [ "$1" = "-h" ] || [ "$1" = "--help" ]; then
  cat <<'EOF'
Termux Studio — Adaptive Wired & Native ADB Bridge
Usage: adb-bridge <command> [args...]

Adaptive Wired Commands:
  status                        Show connection role, wired ADB link, local adbd & connected targets (JSON)
  role                          Detect Host (sending -d) vs Peripheral (receiving from host machine)
  source [--deep]               Fetch full connected-source telemetry (OTG ADB peer, upstream host, or local)
  transports                    Inspect wired USB ADB transports, adbd daemon & native USB ADB interfaces
  wired-shell <cmd...>          Run shell command adaptively (outbound adb -d when hosting; local receiver fallback)
  logcat-snap [lines]           Capture logcat snapshot from connected wired target or local receiver
  probe-usb [dev|vid:pid|first] Native USB ADB CNXN wire handshake without requiring android-tools

Standard ADB Commands:
  devices [-l]                  List connected USB/OTG ADB targets
  usb                           Switch target to wired USB transport mode
  forward <local> <remote>      Forward local port/socket to remote (e.g. forward 8080 8080)
  reverse <remote> <local>      Reverse remote port/socket to local
  shell <cmd...>                Execute shell command on connected ADB target
  install [-r] <apk>            Install APK onto connected ADB target
  push <local> <remote>         Push file to connected ADB target
  pull <remote> <local>         Pull file from connected ADB target
  logcat -d [args...]           Dump logcat from connected ADB target
  ui                            Open Material 3 Wired USB, OTG & ADB Suite
  <any adb args...>             Pass any arbitrary ADB flags/subcommands directly
EOF
  exit 0
fi

[ -r "$PORT_FILE" ] && [ -r "$TOKEN_FILE" ] || die "Termux Studio bridge is not running."
PORT=$(cat "$PORT_FILE" 2>/dev/null)
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)

CMD_LINE="ADB_BRIDGE"
if [ $# -eq 0 ]; then
  CMD_LINE="$CMD_LINE $(b64 status)"
else
  for arg in "$@"; do
    CMD_LINE="$CMD_LINE $(b64 "$arg")"
  done
fi
REQ=$(printf 'AUTH %s\n%s\n' "$TOKEN" "$CMD_LINE")

RESP=""
if [ -n "$BASH_VERSION" ]; then
  if { exec 3<>"/dev/tcp/127.0.0.1/$PORT"; } 2>/dev/null; then
    printf '%s\n' "$REQ" >&3
    IFS= read -r -u 3 RESP || RESP=""
    exec 3>&- 3<&-
  fi
fi
if [ -z "$RESP" ] && command -v nc >/dev/null 2>&1; then
  RESP=$(printf '%s\n' "$REQ" | nc 127.0.0.1 "$PORT" 2>/dev/null | head -n 1)
fi
if [ -z "$RESP" ] && command -v python3 >/dev/null 2>&1; then
  RESP=$(python3 -c 'import socket,sys; s=socket.create_connection(("127.0.0.1",int(sys.argv[1])),45); s.sendall((sys.argv[2]+"\n").encode()); print(s.makefile().readline().strip()); s.close()' "$PORT" "$REQ" 2>/dev/null)
fi
[ -n "$RESP" ] || die "Cannot connect to Termux Studio bridge on 127.0.0.1:$PORT"

case "$RESP" in
  OK\ *)
    printf '%s\n' "$(printf '%s' "${RESP#OK }" | base64 -d 2>/dev/null)"
    exit 0
    ;;
  ERR\ *)
    MSG=$(printf '%s' "${RESP#ERR }" | base64 -d 2>/dev/null)
    [ -n "$MSG" ] && die "$MSG" || die "${RESP#ERR }"
    ;;
  *)
    die "unexpected response: $RESP"
    ;;
esac
