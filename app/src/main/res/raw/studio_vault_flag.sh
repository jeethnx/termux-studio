# Termux Studio Secret Vault -v Flag Shell Hook
# Auto-managed by Termux Studio; sourced from bash.bashrc and distro studio_native_env.sh.
[ -n "${BASH_VERSION:-}" ] || return 0

_studio_vault_is_stub() {
  local f="$1"
  [ -f "$f" ] || return 1
  head -n 2 "$f" 2>/dev/null | grep -q "TERMUX-STUDIO-VAULT-LOCKED:" 2>/dev/null
}

_studio_vault_dispatch() {
  local cmd="$1"; shift
  local cfg=""
  if [ -r "${PREFIX:-/data/data/com.termux/files/usr}/tmp/.studio_vault_flag_cfg" ]; then
    cfg="${PREFIX:-/data/data/com.termux/files/usr}/tmp/.studio_vault_flag_cfg"
  elif [ -r "/tmp/.studio_vault_flag_cfg" ]; then
    cfg="/tmp/.studio_vault_flag_cfg"
  fi
  local VAULT_FLAG_ENABLED=1
  local VAULT_FLAG_CMDS="nano,vim,vi,micro,nvim,sh,bash,python3"
  [ -n "$cfg" ] && . "$cfg" 2>/dev/null

  # Check if cmd is in the user's configured vault commands list
  local allowed=0
  case ",$VAULT_FLAG_CMDS," in
    *",$cmd,"*) allowed=1 ;;
  esac

  local has_v=0
  local target=""
  local other_args=()
  local arg
  for arg in "$@"; do
    if [ "$arg" = "-v" ] && [ "$VAULT_FLAG_ENABLED" = "1" ] && [ "$allowed" = "1" ]; then
      has_v=1
    else
      if [ -z "$target" ]; then
        case "$arg" in
          -*) other_args+=("$arg") ;;
          *) target="$arg" ;;
        esac
      else
        other_args+=("$arg")
      fi
    fi
  done

  if [ -n "$target" ]; then
    local is_runner=0
    case "$cmd" in
      sh|bash|zsh|python|python3|node|perl|ruby) is_runner=1 ;;
    esac

    if [ "$has_v" = "1" ]; then
      if [ "$is_runner" = "1" ]; then
        studio-vault-cli run "$cmd" "$target" "${other_args[@]}"
      else
        studio-vault-cli edit "$cmd" "$target" "${other_args[@]}"
      fi
      return $?
    fi

    # Even without -v, if the target is already a vault-locked stub, gate with Vault PIN/Biometrics
    if _studio_vault_is_stub "$target"; then
      if [ "$is_runner" = "1" ]; then
        studio-vault-cli run "$cmd" "$target" "${other_args[@]}"
      else
        studio-vault-cli edit "$cmd" "$target" "${other_args[@]}"
      fi
      return $?
    fi
  fi

  command "$cmd" "$@"
}

_studio_vault_register_wrappers() {
  local cfg=""
  if [ -r "${PREFIX:-/data/data/com.termux/files/usr}/tmp/.studio_vault_flag_cfg" ]; then
    cfg="${PREFIX:-/data/data/com.termux/files/usr}/tmp/.studio_vault_flag_cfg"
  elif [ -r "/tmp/.studio_vault_flag_cfg" ]; then
    cfg="/tmp/.studio_vault_flag_cfg"
  fi
  local VAULT_FLAG_CMDS="nano,vim,vi,micro,nvim,sh,bash,python3"
  [ -n "$cfg" ] && . "$cfg" 2>/dev/null
  local IFS=','
  local c
  for c in $VAULT_FLAG_CMDS; do
    case "$c" in
      ''|*[!A-Za-z0-9._-]*) continue ;;
    esac
    eval "${c}() { _studio_vault_dispatch \"${c}\" \"\$@\"; }"
  done
}

_studio_vault_register_wrappers
