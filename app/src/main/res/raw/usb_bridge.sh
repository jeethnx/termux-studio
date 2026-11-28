#!/data/data/com.termux/files/usr/bin/sh
# usb-bridge: Termux Studio Native USB Port, OTG Host/Peripheral & Storage Formatter CLI
# Works natively in Termux, Debian, Ubuntu, and Alpine.
if [ -z "$BASH_VERSION" ]; then
  if [ -z "$STUDIO_ENV" ] && [ -x /data/data/com.termux/files/usr/bin/bash ]; then exec /data/data/com.termux/files/usr/bin/bash "$0" "$@"; fi
  if command -v bash >/dev/null 2>&1; then exec bash "$0" "$@"; fi
fi

TMP_DIR="${PREFIX:-/data/data/com.termux/files/usr}/tmp"
[ -r "$TMP_DIR/.vault_port" ] || TMP_DIR="/tmp"
PORT_FILE="$TMP_DIR/.vault_port"
TOKEN_FILE="$TMP_DIR/.studio_bridge_token"

die() { echo "usb-bridge: $*" >&2; exit 1; }
b64() { printf '%s' "$1" | base64 | tr -d '\n'; }

if [ "$1" = "-h" ] || [ "$1" = "--help" ]; then
  cat <<'EOF'
Termux Studio — Native USB Port, OTG, Adaptive Role & Storage Bridge
Usage: usb-bridge <subcommand> [args...]

Subcommands:
  status                                  USB-C port state, adaptive role, UDC gadget functions & OTG counts (JSON)
  role                                    Detect whether this device is Hosting OTG, Connected to Host, or Idle (JSON)
  source [--deep]                         Fetch telemetry from the connected USB source (OTG peer, host machine, or local)
  probe-adb [dev|vid:pid|first]           Perform native USB ADB CNXN (0x4E584E43) wire handshake with OTG ADB peer
  storage                                 List removable SD cards & connected USB OTG mass-storage drives (JSON)
  format <volId|usbPath> [FAT32|EXFAT] [LABEL]
                                          Format removable SD card or USB OTG drive (internal storage strictly blocked)
  list | ls                               Enumerate attached USB OTG devices, interfaces & endpoints (JSON)
  accessories                             List attached Android Open Accessory (AOA) endpoints (JSON)
  info [dev|vid:pid|first]                Detailed descriptor tree for a specific USB OTG device
  grant [dev|vid:pid|first]               Request Android runtime USB permission for an OTG device
  descriptors [dev|vid:pid|first]         Open device & dump raw USB descriptors in hex/ASCII
  serial-start [dev] [baud] [tcpPort]     Start zero-root USB-Serial TCP bridge (CDC-ACM/FTDI/CP210x/CH340)
                                          Defaults: dev=first, baud=115200, tcpPort=18880 (127.0.0.1:18880)
  serial-stop [tcpPort]                   Stop USB-Serial TCP bridge (or all bridges if port omitted)
  control <dev> <reqType> <req> <val> <idx> [hexPayloadOrRxLen]
                                          Execute raw USB controlTransfer (IN or OUT)
  bulk-in <dev> <epHex> [maxBytes]        Read raw packet from Bulk IN endpoint (e.g. 0x81)
  bulk-out <dev> <epHex> <hexBytes>       Write raw hex bytes to Bulk OUT endpoint (e.g. 0x01)
  ui                                      Open the Material 3 Wired USB, OTG & ADB Suite
EOF
  exit 0
fi

[ -r "$PORT_FILE" ] && [ -r "$TOKEN_FILE" ] || die "Termux Studio bridge is not running."
PORT=$(cat "$PORT_FILE" 2>/dev/null)
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)

CMD_LINE="USB_BRIDGE"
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
