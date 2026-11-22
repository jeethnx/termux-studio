#!/data/data/com.termux.studio/files/usr/bin/bash
# rish: Native Termux Studio Shizuku / ADB interactive & command shell (UID 2000 / UID 0)
#   rish                       interactive privileged shell
#   rish -c "cmd | grep x"     run command string (supports piped stdin & exact exit code)
#   rish pm list packages      run command with arguments
#   rish --status              show live Shizuku / Wireless ADB bridge status
# Auto-managed by Termux Studio; no external rish_shizuku.dex required.

export PREFIX="${PREFIX:-/data/data/com.termux.studio/files/usr}"
export HOME="${HOME:-/data/data/com.termux.studio/files/home}"
export TMPDIR="${TMPDIR:-$PREFIX/tmp}"
export PATH="$PREFIX/bin:$PATH"
export RISH_APPLICATION_ID="com.termux.studio"

PORT_FILE="$TMPDIR/.shizuku_port"
TOKEN_FILE="$TMPDIR/.studio_bridge_token"

case "$1" in
  -h|--help)
    cat << 'EOF'
Usage: rish [OPTIONS] [-c "command" | command [args...]]
Native Shizuku shell built into Termux Studio (with automatic Wireless ADB fallback).

Options:
  -c <cmd>    Execute command string via /system/bin/sh -c (forwards piped stdin)
  --status    Display live Shizuku / Wireless ADB privilege bridge status
  -h, --help  Show this help message
EOF
    exit 0
    ;;
esac

if [ ! -r "$PORT_FILE" ] || [ ! -r "$TOKEN_FILE" ]; then
  echo "rish: bridge not initialized yet (restart Termux session and retry)" >&2
  exit 1
fi

PORT=$(cat "$PORT_FILE" 2>/dev/null)
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)
case "$PORT" in
  ''|*[!0-9]*) echo "rish: invalid bridge port" >&2; exit 1 ;;
esac

if ! { exec 3<>"/dev/tcp/127.0.0.1/$PORT"; } 2>/dev/null; then
  echo "rish: cannot connect to native bridge on 127.0.0.1:$PORT" >&2
  exit 1
fi

if [ "$1" = "--status" ]; then
  printf 'AUTH %s\nSTATUS\n' "$TOKEN" >&3
  IFS= read -r -u 3 RESP
  exec 3>&- 3<&-
  case "$RESP" in
    OK*) printf '%s\n' "${RESP#OK }"; exit 0 ;;
    ERR*) printf '%s\n' "${RESP#ERR }" >&2; exit 1 ;;
    *) echo "rish: unexpected status response" >&2; exit 1 ;;
  esac
fi

if [ $# -eq 0 ]; then
  if [ ! -t 0 ]; then
    # Non-interactive stdin piped directly into `rish` (execute stdin as sh script)
    CMD=$(cat)
    CMD_B64=$(printf '%s' "$CMD" | base64 | tr -d '\n')
    printf 'AUTH %s\nEXEC %s\n' "$TOKEN" "$CMD_B64" >&3
    MODE="EXEC"
  else
    CWD_B64=$(printf '%s' "$PWD" | base64 | tr -d '\n')
    printf 'AUTH %s\nCWD %s\nSHELL\n' "$TOKEN" "$CWD_B64" >&3
    MODE="SHELL"
  fi
else
  NO_STDIN=0
  if [ "$1" = "-n" ]; then
    NO_STDIN=1
    shift
  fi
  if [ "$1" = "-c" ]; then
    shift
    CMD="$*"
  else
    CMD=""
    for arg in "$@"; do
      q=$(printf "%s" "$arg" | sed "s/'/'\\\\''/g")
      if [ -z "$CMD" ]; then
        CMD="'$q'"
      else
        CMD="$CMD '$q'"
      fi
    done
  fi

  CMD_B64=$(printf '%s' "$CMD" | base64 | tr -d '\n')
  if [ "$NO_STDIN" -eq 0 ] && [ ! -t 0 ]; then
    STDIN_TMP=$(mktemp "$TMPDIR/.rish_in.XXXXXX" 2>/dev/null || echo "$TMPDIR/.rish_in.$$")
    cat > "$STDIN_TMP"
    STDIN_LEN=$(wc -c < "$STDIN_TMP" | tr -d '[:space:]')
    printf 'AUTH %s\nEXEC_STDIN %s %s\n' "$TOKEN" "${STDIN_LEN:-0}" "$CMD_B64" >&3
    if [ "${STDIN_LEN:-0}" -gt 0 ]; then
      cat "$STDIN_TMP" >&3
    fi
    rm -f "$STDIN_TMP" 2>/dev/null
  else
    printf 'AUTH %s\nEXEC %s\n' "$TOKEN" "$CMD_B64" >&3
  fi
  MODE="EXEC"
fi

IFS= read -r -u 3 STATUS
case "$STATUS" in
  OK) ;;
  ERR*) exec 3>&- 3<&-; echo "rish: ${STATUS#ERR }" >&2; exit 1 ;;
  *) exec 3>&- 3<&-; echo "rish: unexpected bridge response" >&2; exit 1 ;;
esac

if [ "$MODE" = "SHELL" ]; then
  COLS=$(tput cols 2>/dev/null || echo 80)
  ROWS=$(tput lines 2>/dev/null || echo 24)
  printf 'export COLUMNS=%s LINES=%s TERM=xterm-256color RISH_APPLICATION_ID=com.termux.studio PS1="rish:$PWD \\$ "\n' "$COLS" "$ROWS" >&3
  trap 'stty sane 2>/dev/null' EXIT INT TERM
  exec 4<&0
  cat <&3 &
  READER=$!
  cat <&4 >&3 &
  WRITER=$!
  wait "$READER" 2>/dev/null
  kill "$WRITER" 2>/dev/null
  exec 3>&- 3<&-
  stty sane 2>/dev/null
  exit 0
fi

CODE=0
while IFS= read -r -u 3 LINE || [ -n "$LINE" ]; do
  case "$LINE" in
    __ADB_SU_EXIT__=*) CODE="${LINE#__ADB_SU_EXIT__=}"; break ;;
    *) printf '%s\n' "$LINE" ;;
  esac
done
exec 3>&- 3<&-
case "$CODE" in
  ''|*[!0-9]*) CODE=1 ;;
esac
exit "$CODE"
