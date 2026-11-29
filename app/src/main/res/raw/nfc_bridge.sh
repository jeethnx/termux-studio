#!/data/data/com.termux/files/usr/bin/sh
# nfc-bridge / studio-nfc: Termux Studio Native On-Device NFC Reader, Writer & Built-In HCE Emulator CLI
# Works natively in Termux, Debian, Ubuntu, and Alpine.
if [ -z "$BASH_VERSION" ]; then
  if [ -z "$STUDIO_ENV" ] && [ -x /data/data/com.termux/files/usr/bin/bash ]; then exec /data/data/com.termux/files/usr/bin/bash "$0" "$@"; fi
  if command -v bash >/dev/null 2>&1; then exec bash "$0" "$@"; fi
fi

TMP_DIR="${PREFIX:-/data/data/com.termux/files/usr}/tmp"
[ -r "$TMP_DIR/.vault_port" ] || TMP_DIR="/tmp"
PORT_FILE="$TMP_DIR/.vault_port"
TOKEN_FILE="$TMP_DIR/.studio_bridge_token"

die() { echo "nfc-bridge: $*" >&2; exit 1; }
b64() { printf '%s' "$1" | base64 | tr -d '\n'; }

if [ "$1" = "-h" ] || [ "$1" = "--help" ]; then
  cat <<'EOF'
Termux Studio — Native NFC Reader, Writer & Built-In HCE Emulator CLI
Usage: nfc-bridge <subcommand> [args...]   (alias: studio-nfc)

Built-In NFC Emulator (HCE / ISO 7816-4 Type 4 Tag + Signal Mimicry):
  emu status                              Show HCE emulator state, active payload, AIDs & rules (JSON)
  emu start                               Enable the built-in HCE NFC emulator
  emu stop                                Pause / disable the built-in HCE NFC emulator
  emu mode <hybrid|ndef|apdu>             Switch emulator mode (Hybrid, Type-4 NDEF only, or Custom APDU)
  emu writable <on|off>                   Allow external NFC writers to update our emulated NDEF tag
  emu write-text <text...>                Load a UTF-8 NDEF Text payload into the built-in emulator
  emu write-uri <url>                     Load an NDEF URI/URL payload into the built-in emulator
  emu write-wifi <ssid> [password]        Load a Wi-Fi WSC config payload into the built-in emulator
  emu write-vcard <name> <phone> [email]  Load a vCard contact payload into the built-in emulator
  emu write-mime <mimeType> <data...>     Load a custom MIME record into the built-in emulator
  emu write-raw <hexBytes>                Load raw NDEF / binary bytes into the built-in emulator
  emu mimic-last                          Clone the last scanned physical tag straight into the emulator
  emu rule add <matchHex> <respHex> [lbl] Add a custom APDU signal mimicry rule (use '*' for wildcard)
  emu rule list                           List all custom APDU mimicry rules (JSON)
  emu rule rm <idOrMatchHex>              Remove a custom APDU mimicry rule
  emu rule clear                          Clear all custom APDU mimicry rules
  emu default <respHex>                   Set fallback APDU response hex (default: 6A82)
  emu test <apduHex>                      Run a local loopback APDU test against the HCE engine
  emu log                                 View live RX/TX APDU signal traffic log (JSON)
  emu clear-log                           Clear the live APDU traffic log

Physical Tag Scanner, Direct Writer & Automation:
  status                                  NFC hardware, HCE emulator state, task rules & last tag (JSON)
  read | last                             Read last scanned NFC tag (or wait up to 12s for a foreground tap)
  write-text <text...>                    Write UTF-8 NDEF Text record to a physical NFC tag
  write-uri <url>                         Write NDEF URI/URL record to a physical NFC tag
  write-mime <mimeType> <payload...>      Write custom NDEF MIME record to a physical NFC tag
  write-task <label> <command...>         Write an executable Termux Studio Task record onto a tag
  dump                                    Arm/dump raw memory pages of a physical tag
  clone                                   Clone the last scanned tag's NDEF onto another physical tag
  erase | format                          Format / erase NDEF payload on a physical NFC tag
  lock                                    Permanently lock a physical NFC tag as Read-Only
  transceive <hexBytes>                   Send raw RF / ISO-DEP APDU / NfcA / NfcV frame & read hex response
  tasks                                   List all UID -> shell command automation rules (JSON)
  bind-task <uidHex|*> <label> <cmd...>   Bind an NFC tag UID (or '*' wildcard) to run a Termux command
  unbind-task <uidHex>                    Remove a UID task automation rule
  cancel                                  Cancel armed pending physical tag write/lock/erase operation
  ui | open                               Open the full-page NFC & HCE Emulator Suite
EOF
  exit 0
fi

[ -r "$PORT_FILE" ] && [ -r "$TOKEN_FILE" ] || die "Termux Studio bridge is not running."
PORT=$(cat "$PORT_FILE" 2>/dev/null)
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)

CMD_LINE="NFC_BRIDGE"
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
  RESP=$(python3 -c 'import socket,sys; s=socket.create_connection(("127.0.0.1",int(sys.argv[1])),20); s.sendall((sys.argv[2]+"\n").encode()); print(s.makefile().readline().strip()); s.close()' "$PORT" "$REQ" 2>/dev/null)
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
