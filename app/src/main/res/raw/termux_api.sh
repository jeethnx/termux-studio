#!/data/data/com.termux.studio/files/usr/bin/bash
# Native built-in Termux:API bridge client ($PREFIX/libexec/termux-api)
# Connects directly to com.termux.studio's in-app StudioTermuxApiServer over authenticated loopback TCP.
# Works seamlessly with all official termux-* CLI scripts — no separate Termux:API APK needed.

export PREFIX="${PREFIX:-/data/data/com.termux.studio/files/usr}"
export TMPDIR="${TMPDIR:-$PREFIX/tmp}"

PORT_FILE="$TMPDIR/.termux_api_port"
TOKEN_FILE="$TMPDIR/.studio_bridge_token"

if [ $# -lt 1 ]; then
  echo "Usage: termux-api <ApiMethod> [args...]" >&2
  exit 1
fi

METHOD="$1"
shift

if [ ! -r "$PORT_FILE" ] || [ ! -r "$TOKEN_FILE" ]; then
  echo "termux-api: built-in API server not initialized yet" >&2
  exit 1
fi

PORT=$(cat "$PORT_FILE" 2>/dev/null)
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)
case "$PORT" in
  ''|*[!0-9]*) echo "termux-api: invalid API port" >&2; exit 1 ;;
esac

# Only consume stdin for methods that actually accept piped stdin (never drain parent script stdin!).
NEEDS_STDIN=0
ALL_ARGS=" $* "
case "$METHOD" in
  Toast|Notification|SmsSend)
    NEEDS_STDIN=1
    ;;
  Clipboard)
    case "$ALL_ARGS" in *" --ez set true "*) NEEDS_STDIN=1 ;; esac
    ;;
  TextToSpeech)
    case "$ALL_ARGS" in *" LIST_AVAILABLE "*) NEEDS_STDIN=0 ;; *) NEEDS_STDIN=1 ;; esac
    ;;
  Share)
    case "$ALL_ARGS" in *" --es file "*) NEEDS_STDIN=0 ;; *) NEEDS_STDIN=1 ;; esac
    ;;
  SAF)
    case "$ALL_ARGS" in *" writeDocument "*) NEEDS_STDIN=1 ;; esac
    ;;
  Keystore)
    case "$ALL_ARGS" in *" sign "*|*" verify "*) NEEDS_STDIN=1 ;; esac
    ;;
esac

if ! { exec 3<>"/dev/tcp/127.0.0.1/$PORT"; } 2>/dev/null; then
  echo "termux-api: cannot connect to built-in Termux:API server on 127.0.0.1:$PORT" >&2
  exit 1
fi

{
  printf 'AUTH %s\n' "$TOKEN"
  printf 'METHOD %s\n' "$METHOD"
  for arg in "$@"; do
    printf 'ARG %s\n' "$(printf '%s' "$arg" | base64 | tr -d '\n')"
  done
  if [ "$NEEDS_STDIN" -eq 1 ] && [ ! -t 0 ]; then
    STDIN_B64=$(base64 | tr -d '\n')
    if [ -n "$STDIN_B64" ]; then
      printf 'STDIN_B64 %s\n' "$STDIN_B64"
    fi
  fi
  printf 'RUN\n'
} >&3

EXIT_CODE=0
while IFS= read -r -u 3 LINE || [ -n "$LINE" ]; do
  case "$LINE" in
    STDOUT_B64\ *)
      PAYLOAD="${LINE#STDOUT_B64 }"
      if [ -n "$PAYLOAD" ]; then
        printf '%s' "$PAYLOAD" | base64 -d 2>/dev/null
      fi
      ;;
    STDERR_B64\ *)
      PAYLOAD="${LINE#STDERR_B64 }"
      if [ -n "$PAYLOAD" ]; then
        printf '%s' "$PAYLOAD" | base64 -d >&2 2>/dev/null
      fi
      ;;
    EXIT\ *)
      EXIT_CODE="${LINE#EXIT }"
      break
      ;;
    ERR\ *)
      printf 'termux-api: %s\n' "${LINE#ERR }" >&2
      EXIT_CODE=1
      break
      ;;
  esac
done

exec 3>&- 3<&-
case "$EXIT_CODE" in
  ''|*[!0-9]*) EXIT_CODE=1 ;;
esac
exit "$EXIT_CODE"
