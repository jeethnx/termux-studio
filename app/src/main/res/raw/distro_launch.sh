#!/data/data/com.termux.studio/files/usr/bin/sh
# Termux Studio: verified proot-distro installer & auto-launcher (POSIX sh).
# Usage: sh studio-distro-launch.sh <debian|ubuntu|alpine|archlinux|fedora|kali>
# Auto-generated from res/raw/distro_launch.sh and overwritten on every launch.

DISTRO="$1"
TAG="$DISTRO"
SCRIPT_DIR=$(dirname "$0")
# shellcheck source=/dev/null
. "$SCRIPT_DIR/studio-common.sh" || { echo "studio-common.sh is missing next to this script"; exit 1; }

PD_DIR="$PREFIX_DIR/var/lib/proot-distro"
ROOTFS_BASE="$PD_DIR/installed-rootfs"
ROOTFS="$ROOTFS_BASE/$DISTRO"
PLUGIN="$PREFIX_DIR/etc/proot-distro/$DISTRO.sh"
SUCCESS=0
INSTALLED=0
INSTALL_STARTED=0

case "$DISTRO" in
  debian)    NAME="Debian" ;;
  ubuntu)    NAME="Ubuntu" ;;
  alpine)    NAME="Alpine" ;;
  archlinux) NAME="Arch Linux" ;;
  fedora)    NAME="Fedora" ;;
  kali)      NAME="Kali Linux" ;;
  *) printf 'Unsupported environment: %s\n' "$DISTRO"; exit 1 ;;
esac

# Architecture (aarch64 / arm / x86_64 / i686) + proot flags that keep the Galaxy S26 Ultra and
# other Android 15/16 kernels from killing proot children with SIGSYS.
detect_distro_arch
export_proot_env

# ---------------------------------------------------------------------------------------------
# Stage B: rootfs integrity verification.
# Symlinks inside a rootfs may be absolute (for example Alpine's /bin/sh -> /bin/busybox), so they
# are resolved the way the guest sees them: absolute targets are re-rooted at $ROOTFS.
# ---------------------------------------------------------------------------------------------
rootfs_resolve() {
  _p="$1"
  _n=0
  while [ "$_n" -lt 20 ]; do
    _full="$ROOTFS$_p"
    if [ -L "$_full" ]; then
      _t=$(readlink "$_full") || return 1
      case "$_t" in
        /*) _p="$_t" ;;
        *)  _p="$(dirname "$_p")/$_t" ;;
      esac
      _n=$((_n + 1))
    else
      [ -e "$_full" ] || return 1
      printf '%s\n' "$_full"
      return 0
    fi
  done
  return 1
}

rootfs_exec() {
  _f=$(rootfs_resolve "$1") || return 1
  [ -f "$_f" ] && [ -x "$_f" ]
}

# /etc/os-release exists AND /bin/sh (or /usr/bin/sh) is an executable binary.
distro_rootfs_ok() {
  [ -d "$ROOTFS" ] || return 1
  rootfs_resolve /etc/os-release > /dev/null || return 1
  rootfs_exec /bin/sh || rootfs_exec /usr/bin/sh
}

# $PREFIX/etc/proot-distro/<distro>.sh registers the distro with proot-distro.
distro_registered() {
  [ -f "$PLUGIN" ]
}

is_distro_ready() {
  distro_rootfs_ok && distro_registered
}

launch_distro() {
  clear
  if [ -n "$1" ]; then
    exec proot-distro login "$DISTRO" --shared-tmp --user "$1"
  fi
  exec proot-distro login "$DISTRO" --shared-tmp
}

# Kali is not bundled with proot-distro: give it a minimal plugin so the alias is registered.
ensure_kali_plugin() {
  [ "$DISTRO" = "kali" ] || return 0
  [ -f "$PLUGIN" ] && return 0
  mkdir -p "$PREFIX_DIR/etc/proot-distro"
  {
    printf 'DISTRO_NAME="Kali Linux"\n'
    printf 'DISTRO_COMMENT="Kali NetHunter rootfs installed by Termux Studio"\n'
  } > "$PLUGIN"
}

# ---------------------------------------------------------------------------------------------
# 1. Already installed and verified: no installer, no network calls.
# ---------------------------------------------------------------------------------------------
if is_distro_ready && command -v proot-distro > /dev/null 2>&1 && command -v proot > /dev/null 2>&1; then
  ok "$NAME is installed and verified ($DISTRO_ARCH). Launching..."
  launch_distro
fi

# ---------------------------------------------------------------------------------------------
# 2. Stage A: make sure the Termux dependencies are present (only missing ones are installed).
# ---------------------------------------------------------------------------------------------
say "Checking dependencies ($DISTRO_ARCH)..."
ensure_pkgs proot-distro proot tar bsdtar xz-utils curl wget ca-certificates
command -v proot-distro > /dev/null 2>&1 || fail "proot-distro is still unavailable after installation."

distro_rootfs_ok && ensure_kali_plugin
if is_distro_ready; then
  ok "$NAME is installed and verified ($DISTRO_ARCH). Launching..."
  launch_distro
fi

# The rootfs itself is fine but its registration is missing: repair it, never delete user data.
if distro_rootfs_ok && ! distro_registered; then
  warn "$NAME is installed but not registered with proot-distro. Repairing the registration..."
  apt-get install --reinstall -y proot-distro > /dev/null 2>&1
  ensure_kali_plugin
  if is_distro_ready; then
    launch_distro
  fi
  fail "The $NAME rootfs is intact but proot-distro has no '$DISTRO' definition. Update proot-distro and retry."
fi

# ---------------------------------------------------------------------------------------------
# 3. Missing, incomplete or corrupted: clean up first, then install.
# ---------------------------------------------------------------------------------------------
cleanup_partial() {
  if command -v proot-distro > /dev/null 2>&1; then
    proot-distro remove "$DISTRO" 2> /dev/null
  fi
  if [ -n "$DISTRO" ] && [ -n "$ROOTFS_BASE" ]; then
    rm -rf "${ROOTFS_BASE:?}/$DISTRO"
  fi
  rm -f "$TMP_DIR/$DISTRO"* "$TMP_DIR/proot-distro-$DISTRO"* 2> /dev/null
  rm -f "$PD_DIR/dlcache/$DISTRO"* 2> /dev/null
}

on_exit() {
  if [ "$INSTALL_STARTED" = 1 ] && [ "$SUCCESS" != 1 ]; then
    warn "Cleaning up partial files..."
    cleanup_partial
  fi
}
trap on_exit EXIT
trap 'exit 130' INT TERM HUP

INSTALL_STARTED=1
say "Environment missing or incomplete. Cleaning up and starting a fresh setup..."
cleanup_partial

# Older proot-distro releases have no --architecture option: only pass it when it is supported.
ARCH_FLAG=""
if proot-distro help 2>&1 | grep -q -e '--architecture'; then
  ARCH_FLAG="--architecture $DISTRO_ARCH"
fi

do_install() {
  [ -x "$PREFIX_DIR/var/lib/proot-distro/installed-rootfs/$DISTRO/bin/sh" ] && return 0
  chmod -R u+rwx "$PREFIX_DIR/var/lib/proot-distro/installed-rootfs/$DISTRO" 2>/dev/null || true
  rm -rf "$PREFIX_DIR/var/lib/proot-distro/installed-rootfs/$DISTRO"
  # shellcheck disable=SC2086
  if [ "$DISTRO" = "kali" ]; then
    proot-distro install kalilinux/kali-rolling --override-alias kali $ARCH_FLAG
  else
    proot-distro install "$DISTRO" $ARCH_FLAG
  fi
}

verify_install() {
  distro_rootfs_ok || return 1
  ensure_kali_plugin
  is_distro_ready
}

# Best-effort mirror rotation: switch the Termux main repository to a different host.
rotate_mirror() {
  SRC="$PREFIX_DIR/etc/apt/sources.list"
  [ -f "$SRC" ] || return 0
  CURRENT=$(sed -n 's/^deb  *\([^ ]*\) .*/\1/p' "$SRC" | head -n 1)
  CANDIDATES="https://packages-cf.termux.dev/apt/termux-main https://packages.termux.dev/apt/termux-main"
  for f in "$PREFIX_DIR"/etc/termux/mirrors/*/*; do
    [ -f "$f" ] || continue
    URL=$(sed -n 's/^MAIN="\([^"]*\)".*/\1/p' "$f" | head -n 1)
    [ -n "$URL" ] && CANDIDATES="$CANDIDATES $URL"
  done
  PICKED=""
  COUNT=0
  for c in $CANDIDATES; do
    [ "$c" = "$CURRENT" ] && continue
    COUNT=$((COUNT + 1))
  done
  [ "$COUNT" -gt 0 ] || return 0
  WANT=$(( $(date +%s) % COUNT + 1 ))
  IDX=0
  for c in $CANDIDATES; do
    [ "$c" = "$CURRENT" ] && continue
    IDX=$((IDX + 1))
    if [ "$IDX" -eq "$WANT" ]; then PICKED="$c"; break; fi
  done
  [ -n "$PICKED" ] || return 0
  say "Switching Termux mirror to $PICKED"
  cp "$SRC" "$SRC.studio.bak" 2> /dev/null
  printf 'deb %s stable main\n' "$PICKED" > "$SRC"
  if ! apt-get update --fix-missing -y; then
    warn "Mirror did not respond, restoring the previous repository."
    [ -f "$SRC.studio.bak" ] && cp "$SRC.studio.bak" "$SRC"
    apt-get update --fix-missing -y
  fi
}

# Attempt 1 (primary): plain proot-distro install.
say "Attempt 1/3: installing $NAME with proot-distro (this can take a few minutes)..."
if do_install && verify_install; then
  INSTALLED=1
else
  warn "Attempt 1 failed. Cleaning up and switching mirror..."
  cleanup_partial

  # Attempt 2: refresh repositories, update proot-distro, retry.
  say "Attempt 2/3: refreshing repositories and retrying..."
  rotate_mirror
  apt-get update --fix-missing -y
  apt-get install --only-upgrade -y proot-distro proot 2> /dev/null || pkg install -y proot-distro
  if do_install && verify_install; then
    INSTALLED=1
  else
    warn "Attempt 2 failed. Cleaning up for the direct rootfs download..."
    cleanup_partial
  fi
fi

# Attempt 3: download the matching rootfs tarball directly and install it locally.
if [ "$INSTALLED" != 1 ]; then
  say "Attempt 3/3: downloading the $DISTRO_ARCH rootfs tarball directly..."
  case "$DISTRO_ARCH" in
    aarch64) KALI_ARCH="arm64" ;;
    arm)     KALI_ARCH="armhf" ;;
    x86_64)  KALI_ARCH="amd64" ;;
    i686)    KALI_ARCH="i386" ;;
  esac

  TARBALL="$TMP_DIR/$DISTRO-rootfs-fallback.tar.xz"
  mkdir -p "$TMP_DIR"
  if [ "$DISTRO" = "kali" ]; then
    TARBALL_URL="https://kali.download/nethunter-images/current/rootfs/kali-nethunter-rootfs-minimal-$KALI_ARCH.tar.xz"
  else
    TARBALL_URL=$(curl -fsSL "https://api.github.com/repos/termux/proot-distro/releases?per_page=15" 2> /dev/null \
      | grep -o '"browser_download_url": *"[^"]*"' | cut -d'"' -f4 \
      | grep -E "/$DISTRO-([^/]*-)?$DISTRO_ARCH-[^/]*\.tar\.xz$" | head -n 1)
  fi
  [ -n "$TARBALL_URL" ] || fail "Could not find a $DISTRO rootfs for $DISTRO_ARCH at https://github.com/termux/proot-distro/releases"

  say "Downloading $TARBALL_URL"
  curl -fSL --retry 3 --retry-delay 2 -o "$TARBALL" "$TARBALL_URL" || fail "Download failed. Check your network connection."

  # Preferred: let proot-distro install the local archive under the alias.
  proot-distro install "$TARBALL" --name "$DISTRO" > /dev/null 2>&1

  # Fallback: extract manually, the same way proot-distro does.
  if ! distro_rootfs_ok; then
    rm -rf "${ROOTFS_BASE:?}/$DISTRO"
    mkdir -p "$ROOTFS"
    say "Extracting rootfs..."
    proot --link2symlink tar --delay-directory-restore --strip-components=1 --exclude='dev' -xf "$TARBALL" -C "$ROOTFS" \
      || tar --delay-directory-restore --strip-components=1 --exclude='dev' -xf "$TARBALL" -C "$ROOTFS" \
      || fail "Extraction of the rootfs tarball failed."
  fi
  verify_install || fail "Installation of $NAME did not complete."
  INSTALLED=1
fi

# Re-verify, then record what was verified.
verify_install || fail "Installation of $NAME did not complete."
SUCCESS=1
printf 'arch=%s\nverified=%s\n' "$DISTRO_ARCH" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$ROOTFS/.install_verified" 2> /dev/null

# Remove temporary archives.
rm -f "$TMP_DIR/$DISTRO"* "$TMP_DIR/proot-distro-$DISTRO"* 2> /dev/null
rm -f "$PD_DIR/dlcache/$DISTRO"* 2> /dev/null

# Interactive launch prompt: Enter (or the 10 second timeout) launches as root.
printf '\033[1;32mEnvironment ready.\033[0m Press Enter to launch %s (or type a username to configure): ' "$NAME"
USERNAME=""
if [ -r /dev/tty ]; then
  USERNAME=$(timeout 10 sh -c 'read -r u < /dev/tty && printf "%s" "$u"' 2> /dev/null)
fi
printf '\n'

LOGIN_USER=""
case "$USERNAME" in
  "") ;;
  *[!a-z0-9_-]*) warn "Invalid username '$USERNAME' (use a-z, 0-9, _ and -). Launching as root." ;;
  *)
    say "Configuring user '$USERNAME'..."
    proot-distro login "$DISTRO" --shared-tmp -- sh -c "id -u '$USERNAME' > /dev/null 2>&1 || useradd -m -s /bin/sh '$USERNAME' > /dev/null 2>&1 || adduser -D '$USERNAME' > /dev/null 2>&1"
    if proot-distro login "$DISTRO" --shared-tmp -- id -u "$USERNAME" > /dev/null 2>&1; then
      LOGIN_USER="$USERNAME"
    else
      warn "Could not create user '$USERNAME'. Launching as root."
    fi
    ;;
esac

launch_distro "$LOGIN_USER"
