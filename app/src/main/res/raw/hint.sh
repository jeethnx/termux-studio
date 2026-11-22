#!/data/data/com.termux.studio/files/usr/bin/sh
# Termux Studio Native Hint Mode Trigger
# Usage: hint [all|url|ip|git|path|uuid|off]
ARG="${1:-toggle}"
printf '\033]7777;HINT:%s\007' "$ARG"
