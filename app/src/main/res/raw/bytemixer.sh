#!/data/data/com.termux/files/usr/bin/sh
# bytemixer / byte-mixer: Termux Studio Universal Interactive Canvas, All-Media & Sandboxed GUI Engine
# Works natively in Termux, Debian, Ubuntu, and Alpine.
if [ -z "$BASH_VERSION" ]; then
  if [ -z "$STUDIO_ENV" ] && [ -x /data/data/com.termux/files/usr/bin/bash ]; then exec /data/data/com.termux/files/usr/bin/bash "$0" "$@"; fi
  if command -v bash >/dev/null 2>&1; then exec bash "$0" "$@"; fi
fi

TMP_DIR="${PREFIX:-/data/data/com.termux/files/usr}/tmp"
[ -r "$TMP_DIR/.vault_port" ] || TMP_DIR="/tmp"
PORT_FILE="$TMP_DIR/.vault_port"
TOKEN_FILE="$TMP_DIR/.studio_bridge_token"

die() { echo "bytemixer: $*" >&2; exit 1; }
b64() { printf '%s' "$1" | base64 | tr -d '\n'; }

if [ "$1" = "-h" ] || [ "$1" = "--help" ]; then
  cat <<'EOF'
Termux Studio — Byte Mixer (Universal Canvas, All-Media & Sandboxed GUI Engine)
Usage:
  bytemixer                  Open interactive Byte Mixer 2D/WebGL Canvas Studio
  bytemixer --canvas         Open interactive Byte Mixer 2D/WebGL Canvas Studio
  bytemixer <file>           Render any file, media, document, archive, DB, or code GUI

Supported Formats:
  - Canvas & Sandboxed GUI:  HTML, CSS, JS/TS/JSX/TSX, SVG, interactive 2D/WebGL Canvas
  - Images:                  PNG, JPEG, GIF, WebP, BMP, ICO, HEIC/HEIF, AVIF, TIFF
  - Audio (Spectrum Canvas): MP3, WAV, OGG, FLAC, M4A, AAC, OPUS
  - Video (Frame Grab):      MP4, WebM, MKV, MOV, AVI
  - Documents & Data:        PDF, Markdown (GFM), JSON (Tree/Grid), CSV/TSV (Chart), XML, YAML
  - Archives & Databases:    ZIP, JAR, APK, TAR, GZ, SQLite (.db/.sqlite), Binary Hex Inspector
EOF
  exit 0
fi

ARG="${1:---canvas}"
CWD_NOW=$(pwd 2>/dev/null || echo "${HOME:-/}")

[ -r "$PORT_FILE" ] && [ -r "$TOKEN_FILE" ] || die "Termux Studio bridge is not running."
PORT=$(cat "$PORT_FILE" 2>/dev/null)
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)
REQ=$(printf 'AUTH %s\nBYTEMIXER %s %s\n' "$TOKEN" "$(b64 "$ARG")" "$(b64 "$CWD_NOW")")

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
  RESP=$(python3 -c 'import socket,sys; s=socket.create_connection(("127.0.0.1",int(sys.argv[1])),5); s.sendall((sys.argv[2]+"\n").encode()); print(s.makefile().readline().strip()); s.close()' "$PORT" "$REQ" 2>/dev/null)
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
