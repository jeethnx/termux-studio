# Termux Studio shared shell helpers (POSIX sh).
# Sourced by studio-distro-launch.sh and studio-remote-connect.sh. Auto-generated from
# res/raw/studio_common.sh and overwritten on every launch.

PREFIX_DIR="${PREFIX:-/data/data/com.termux.studio/files/usr}"
TMP_DIR="$PREFIX_DIR/tmp"
: "${TAG:=studio}"
export DEBIAN_FRONTEND=noninteractive

say()  { printf '\033[1;36m[%s]\033[0m %s\n' "$TAG" "$*"; }
ok()   { printf '\033[1;32m[%s]\033[0m %s\n' "$TAG" "$*"; }
warn() { printf '\033[1;33m[%s]\033[0m %s\n' "$TAG" "$*"; }
fail() { printf '\033[1;31m[%s]\033[0m %s\n' "$TAG" "$*"; exit 1; }

# ---------------------------------------------------------------------------------------------
# Architecture detection. Sets DISTRO_ARCH to one of: aarch64, arm, x86_64, i686.
# Order: the Termux userland architecture (dpkg), the kernel (uname -m), then the primary ABI that
# the app exported (STUDIO_DEVICE_ABI = Build.SUPPORTED_ABIS[0]) and STUDIO_DISTRO_ARCH.
# ---------------------------------------------------------------------------------------------
map_arch() {
  case "$1" in
    aarch64|arm64|arm64-v8a)             printf 'aarch64' ;;
    armv7l|armv8l|arm|armeabi-v7a|armeabi) printf 'arm' ;;
    x86_64|amd64)                        printf 'x86_64' ;;
    i686|i386|x86)                       printf 'i686' ;;
    *)                                   printf '' ;;
  esac
}

detect_distro_arch() {
  DISTRO_ARCH=""
  for _raw in "$(dpkg --print-architecture 2>/dev/null)" "$(uname -m 2>/dev/null)" \
              "$STUDIO_DEVICE_ABI" "$STUDIO_DISTRO_ARCH"; do
    DISTRO_ARCH=$(map_arch "$_raw")
    [ -n "$DISTRO_ARCH" ] && break
  done
  [ -n "$DISTRO_ARCH" ] || fail "Unsupported CPU architecture: $(uname -m)"
  export DISTRO_ARCH
}

# Newer 64-bit-only SoCs (for example the Samsung Galaxy S26 Ultra, arm64-v8a) apply strict seccomp
# filters and phantom-process limits: proot children abort with SIGSYS unless seccomp is disabled.
export_proot_env() {
  export PROOT_NO_SECCOMP=1
  export PROOT_TMP_DIR="$TMP_DIR"
  mkdir -p "$PROOT_TMP_DIR" 2>/dev/null
}

# ---------------------------------------------------------------------------------------------
# Stage A: verified Termux package checks. A package counts as installed only when dpkg reports
# "install ok installed" AND its primary binary exists in $PREFIX/bin.
# ---------------------------------------------------------------------------------------------
pkg_primary_bin() {
  case "$1" in
    xz-utils)        printf 'xz' ;;
    openssh)         printf 'ssh' ;;
    ca-certificates) printf '' ;;
    *)               printf '%s' "$1" ;;
  esac
}

is_pkg_installed() {
  _pkg="$1"
  dpkg -s "$_pkg" 2>/dev/null | grep -q "Status: install ok installed" || return 1
  _bin=$(pkg_primary_bin "$_pkg")
  if [ -n "$_bin" ]; then
    [ -x "$PREFIX_DIR/bin/$_bin" ] || return 1
  else
    [ -f "$PREFIX_DIR/etc/tls/cert.pem" ] || return 1
  fi
  return 0
}

# ensure_pkgs <pkg>...: skips what is verified installed (zero network calls when nothing is
# missing), repairs an interrupted dpkg, installs ONLY the missing packages and re-verifies them.
ensure_pkgs() {
  _missing=""
  for _pkg in "$@"; do
    is_pkg_installed "$_pkg" || _missing="$_missing $_pkg"
  done

  if [ -z "$_missing" ]; then
    ok "All required packages are already installed."
    return 0
  fi

  if [ -n "$(dpkg --audit 2>/dev/null)" ]; then
    warn "A previous dpkg run was interrupted. Repairing..."
    dpkg --configure -a --force-confold || warn "dpkg --configure -a reported problems."
  fi

  say "Installing missing packages:$_missing"
  # shellcheck disable=SC2086
  if ! pkg install -y $_missing; then
    warn "pkg install failed, retrying through apt-get with a refreshed index..."
    apt-get update --fix-missing -y
    # shellcheck disable=SC2086
    apt-get install -y -o Dpkg::Options::=--force-confold $_missing
  fi

  _still=""
  for _pkg in $_missing; do
    is_pkg_installed "$_pkg" || _still="$_still $_pkg"
  done
  [ -z "$_still" ] || fail "Could not install:$_still. Check your network and retry."
  ok "Installed:$_missing"
}
