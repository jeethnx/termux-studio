#!/data/data/com.termux/files/usr/bin/sh
# studio-clip: Termux Studio Native Clipboard History & Secret-Safe Paste Guard CLI
# Works natively in Termux, Debian, Ubuntu, and Alpine.
if [ -z "$BASH_VERSION" ]; then
  if [ -z "$STUDIO_ENV" ] && [ -x /data/data/com.termux/files/usr/bin/bash ]; then exec /data/data/com.termux/files/usr/bin/bash "$0" "$@"; fi
  if command -v bash >/dev/null 2>&1; then exec bash "$0" "$@"; fi
fi

TMP_DIR="${PREFIX:-/data/data/com.termux/files/usr}/tmp"
[ -r "$TMP_DIR/.vault_port" ] || TMP_DIR="/tmp"
PORT_FILE="$TMP_DIR/.vault_port"
TOKEN_FILE="$TMP_DIR/.studio_bridge_token"

die() { echo "studio-clip: $*" >&2; exit 1; }
b64() { printf '%s' "$1" | base64 | tr -d '\n'; }

if [ "$1" = "-h" ] || [ "$1" = "--help" ]; then
  cat <<'EOF'
Termux Studio — Native Clipboard History & Secret-Safe Paste Guard
Usage: studio-clip <subcommand> [args...]

Subcommands:
  list [--json]                     List clipboard history (secrets automatically masked)
  get [index]                       Print raw clipboard entry at index (default: 0 = latest)
  set [--sensitive] [text...]       Copy text (or piped stdin) with Secret-Safe EXTRA_IS_SENSITIVE guard
  clear [--all]                     Clear unpinned history (or --all including pinned)
  ui                                Open the Material 3 Clipboard History & Secret Guard dialog
EOF
  exit 0
fi

[ -r "$PORT_FILE" ] && [ -r "$TOKEN_FILE" ] || die "Termux Studio bridge is not running."
PORT=$(cat "$PORT_FILE" 2>/dev/null)
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)

STDIN_B64="-"
if [ "$1" = "set" ] && [ ! -t 0 ]; then
  STDIN_B64=$(head -c 65536 | base64 | tr -d '\n')
  [ -n "$STDIN_B64" ] || STDIN_B64="-"
fi

CMD_LINE="CLIPBOARD $STDIN_B64"
if [ $# -eq 0 ]; then
  CMD_LINE="$CMD_LINE $(b64 list)"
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
