#!/usr/bin/env bash
# kpui-backend on the computer in front of you, for trying the apps against a server of your own
# and watching what happens (docs/DEPLOYMENT.md, "On a laptop"). It answers this computer only,
# a phone on a USB cable, and with `wifi on` the devices of the network. No Docker, no domain, no root; needs Linux with systemd and Java 21.
#
#   scripts/laptop.sh install     build it, install it for this user with a menu entry "kpui Server"
#   ... start [--open]            start it, let attached phones reach it; --open shows the live view
#   ... phone                     let phones attached since then reach it
#   ... wifi on|off               let phones in the same network reach it, encrypted, or no longer
#   ... password <username>       give an account a new password when the old one is forgotten
#   ... backup [folder]           back up now, as the server does by itself every day; into the
#                                 folder, which may be on a USB stick, if one is named
#   ... restore [backup]          put back a backup: its name or its folder; without one, list them
#   ... status | logs             how it is, and what it writes
#   ... stop                      stop it; what is stored stays
#   ... uninstall                 remove the program and the menu entry; what is stored stays
#
# --no-phone with `start` leaves attached phones alone.
set -euo pipefail

unit="kpui-backend"
data_home="${XDG_DATA_HOME:-$HOME/.local/share}"
home="$data_home/kpui-backend"
unit_file="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user/$unit.service"
entry="$data_home/applications/dev.kpui.server.desktop"
settings="$home/server.env"

say() { printf '%s\n' "$*"; }

fail() {
  printf '%s\n' "$*" >&2
  # Started from the menu there is no terminal to read this in.
  if [[ ! -t 2 ]] && command -v notify-send >/dev/null; then notify-send "kpui Server" "$*" || true; fi
  exit 1
}

# The number that the settings give $1, or $2.
number() {
  local set=""
  [[ -f "$settings" ]] && set="$(sed -n "s/^$1=\([0-9]\{1,5\}\)[[:space:]]*$/\1/p" "$settings" | tail -n 1)"
  printf '%s' "${set:-$2}"
}

port() { number KPUI_HTTP_PORT 8080; }

# Where the server keeps its backups.
backups_dir() {
  local set=""
  [[ -f "$settings" ]] && set="$(sed -n 's/^KPUI_BACKUPS_DIR=//p' "$settings" | tail -n 1 | sed 's/^"\(.*\)"$/\1/')"
  printf '%s' "${set:-$home/data/backups}"
}

# Runs an administration command of the server on its data, whether it runs or not.
admin() {
  [[ -x "$home/app/bin/kpui-backend" ]] || fail "Not installed yet: scripts/laptop.sh install"
  JAVA_HOME="$(java_home)" KPUI_DATA_DIR="$home/data" KPUI_BACKUPS=true KPUI_BACKUPS_DIR="${backups_to:-$(backups_dir)}" \
    "$home/app/bin/kpui-backend" admin "$@"
}

is_running() { systemctl --user --quiet is-active "$unit"; }

# The home of a Java 21 or newer: JAVA_HOME, the one on the path, or one that Gradle fetched.
java_home() {
  local java major
  for java in "${JAVA_HOME:-/none}/bin/java" "$(command -v java || true)" /usr/lib/jvm/*/bin/java "$HOME"/.gradle/jdks/*/bin/java; do
    [[ -x "$java" ]] || continue
    major="$("$java" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')"
    if [[ "$major" =~ ^[0-9]+$ ]] && ((major >= 21)); then
      java="$(readlink -f "$java")"
      printf '%s' "${java%/bin/java}"
      return
    fi
  done
  return 1
}

adb_program() {
  local adb
  for adb in "$(command -v adb || true)" "${ANDROID_HOME:-/none}/platform-tools/adb" "$HOME/Android/Sdk/platform-tools/adb"; do
    if [[ -x "$adb" ]]; then
      printf '%s' "$adb"
      return
    fi
  done
  return 1
}

# Makes localhost:<port> on every attached phone lead here, over the cable. Android's apps may
# speak plain HTTP to localhost only, and nothing of it passes a network.
reach_phones() {
  local adb serial found=0
  adb="$(adb_program)" || { say "No adb found: a phone cannot reach the server over USB."; return; }
  while read -r serial; do
    if "$adb" -s "$serial" reverse "tcp:$(port)" "tcp:$(port)" >/dev/null; then
      found=1
      say "The phone $serial reaches the server at localhost:$(port)."
    fi
  done < <("$adb" devices | sed -n 's/\tdevice$//p')
  ((found)) || say "No phone attached (USB debugging on?). Later: $home/laptop.sh phone"
}

leave_phones() {
  local adb serial
  adb="$(adb_program)" || return 0
  # Without a server of its own running there is no phone to leave, and none is started for it.
  pgrep -u "$(id -u)" -x adb >/dev/null || return 0
  while read -r serial; do
    "$adb" -s "$serial" reverse --remove "tcp:$(port)" >/dev/null 2>&1 || true
  done < <("$adb" devices | sed -n 's/\tdevice$//p')
}

# The live view; before the first account exists, with the setup token the server printed.
address() {
  local setup
  setup="$(journalctl --user --quiet --output cat "_SYSTEMD_INVOCATION_ID=$(systemctl --user show --property InvocationID --value "$unit")" |
    sed -n 's/^In a browser: \(http[^ ]*\)$/\1/p' | tail -n 1)"
  printf '%s' "${setup:-http://localhost:$(port)/live}"
}

# What the server printed about the port for the network, in this run.
home_network() {
  journalctl --user --quiet --output cat "_SYSTEMD_INVOCATION_ID=$(systemctl --user show --property InvocationID --value "$unit")" |
    grep -E '^(In your own network|The apps ask you to compare this code): ' || true
}

# Turns the port for the network on or off, for this run and the next ones.
wifi() {
  [[ -f "$unit_file" ]] || fail "Not installed yet: scripts/laptop.sh install"
  local wanted
  case "${1:-}" in
    on) wanted="$(number KPUI_HOME_NETWORK_PORT 0)"; [[ "$wanted" != 0 ]] || wanted=8443 ;;
    off) wanted=0 ;;
    *) fail "Say on or off: $home/laptop.sh wifi on" ;;
  esac
  if [[ "$(number KPUI_HOME_NETWORK_PORT 0)" != "$wanted" ]]; then
    if [[ "$wanted" != 0 ]] && (exec 3<>"/dev/tcp/127.0.0.1/$wanted") 2>/dev/null; then
      fail "Another program uses port $wanted. Set KPUI_HOME_NETWORK_PORT to a free one in $settings."
    fi
    touch "$settings"
    sed -i '/^KPUI_HOME_NETWORK_PORT=/d' "$settings"
    if [[ "$wanted" != 0 ]]; then printf '%s\n' "KPUI_HOME_NETWORK_PORT=$wanted" >>"$settings"; fi
    if is_running; then systemctl --user restart "$unit"; fi
  fi
  if [[ "$wanted" == 0 ]]; then
    say "Phones reach the server over a USB cable only."
    return
  fi
  start_server --no-phone "${@:2}"
  say "A firewall on this computer has to let port $wanted in, and UDP port 5353 for the apps to find it. In a network of strangers, turn this off again: laptop.sh wifi off"
}

backup() {
  local backups_to=""
  if [[ $# -ge 1 ]]; then
    [[ -d "$1" ]] || fail "There is no folder $1."
    backups_to="$(cd "$1" && pwd)/kpui-backups"
  fi
  admin backup
}

list_backups() {
  local dir name found=0
  dir="$(backups_dir)"
  for name in "$dir"/????-??-??T??????Z; do
    [[ -f "$name/kpui.db" ]] || continue
    ((found++)) || say "Backups in $dir, the time in the name is UTC:"
    say "  $(basename "$name")"
  done
  ((found)) || fail "There is no backup in $dir yet."
  say "Put one back with: $home/laptop.sh restore <name>"
}

# Puts back the backup $1. What is stored now is backed up first, so this can be undone the same
# way; apps that are signed in send again what they have and the backup lacks.
restore() {
  local from="$1" data="$home/data" was_running=0 aside
  [[ -d "$from" ]] || from="$(backups_dir)/$1"
  [[ -f "$from/kpui.db" ]] || fail "There is no backup $1. The ones there are: $home/laptop.sh restore"
  mkdir -p "$data"
  # Copied before anything else: backing up what is there now may remove the oldest backup.
  rm -rf "$data/restoring"
  mkdir -m 700 "$data/restoring"
  cp "$from/kpui.db" "$data/restoring/kpui.db"
  if [[ -d "$from/blobs" ]]; then
    # Links take no space, and files and photos never change. Another disk needs a copy.
    cp -Rl "$from/blobs" "$data/restoring/blobs" 2>/dev/null || { rm -rf "$data/restoring/blobs"; cp -R "$from/blobs" "$data/restoring/blobs"; }
  fi
  if is_running; then
    was_running=1
    systemctl --user stop "$unit"
  fi
  if [[ -f "$data/kpui.db" ]] && ! admin backup 2>/dev/null; then
    aside="$home/data-before-restore-$(date -u +%Y-%m-%dT%H%M%SZ)"
    mkdir -m 700 "$aside"
    say "What was stored cannot be backed up. It is in $aside now; delete it when nothing is missing."
    cp "$data"/kpui.db* "$aside/"
    [[ ! -d "$data/blobs" ]] || mv "$data/blobs" "$aside/blobs"
  fi
  # The old database's other files belong to it; beside the restored one they would be replayed
  # into it. Uploads begun since start again.
  rm -rf "$data/kpui.db" "$data/kpui.db-wal" "$data/kpui.db-shm" "$data/blobs" "$data/uploads"
  mv "$data/restoring/kpui.db" "$data/kpui.db"
  [[ ! -d "$data/restoring/blobs" ]] || mv "$data/restoring/blobs" "$data/blobs"
  rmdir "$data/restoring"
  # The phones know the certificate that is there now; the backup's is for a computer without one.
  [[ -f "$data/home-network.p12" || ! -f "$from/home-network.p12" ]] || cp "$from/home-network.p12" "$data/home-network.p12"
  admin renew-epoch >/dev/null
  if ((was_running)); then start_server --no-phone; fi
  say "Restored $(basename "$from"). An app that asks for it has to be signed in again; what it has and the backup lacks then comes back."
}

install_server() {
  local repo java
  repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
  [[ -x "$repo/gradlew" ]] || fail "Run this from a clone of kpui-backend: scripts/laptop.sh install"
  java="$(java_home)" || fail "kpui-backend needs Java 21 or newer (set JAVA_HOME if it is installed)."
  "$repo/gradlew" --project-dir "$repo" --quiet :server:installDist

  mkdir -p "$home" "$(dirname "$unit_file")" "$(dirname "$entry")"
  chmod 700 "$home"
  rm -rf "$home/app.new"
  cp -R "$repo/server/build/install/kpui-backend" "$home/app.new"
  local was_running=0
  if is_running; then
    was_running=1
    systemctl --user stop "$unit"
  fi
  rm -rf "$home/app"
  mv "$home/app.new" "$home/app"
  install -m 755 "${BASH_SOURCE[0]}" "$home/laptop.sh.new"
  mv "$home/laptop.sh.new" "$home/laptop.sh"
  cp "$repo/server/src/main/resources/live/icon.svg" "$home/icon.svg"
  if [[ ! -f "$settings" ]]; then
    printf '%s\n' "# Settings of this server, one KPUI_...=value a line ($home/app/bin/kpui-backend --help)." \
      "KPUI_HTTP_PORT=8080" >"$settings"
  fi

  # A small heap and the simplest collector: one person's server is idle nearly always.
  cat >"$unit_file" <<UNIT
[Unit]
Description=kpui server

[Service]
Environment="JAVA_HOME=$java"
Environment="JAVA_OPTS=-Xmx192m -XX:+UseSerialGC -XX:TieredStopAtLevel=1"
Environment="KPUI_DATA_DIR=$home/data"
Environment=KPUI_HTTP_HOST=127.0.0.1
Environment=KPUI_LIVE_VIEW=true
Environment=KPUI_BACKUPS=true
EnvironmentFile=-$settings
ExecStart="$home/app/bin/kpui-backend"
Restart=on-failure
RestartSec=5
# How a JVM ends when it is told to.
SuccessExitStatus=143
UMask=0077
NoNewPrivileges=true

[Install]
WantedBy=default.target
UNIT
  cat >"$entry" <<ENTRY
[Desktop Entry]
Type=Application
Name=kpui Server
Comment=The server of the kpui apps on this computer, and what it does
Exec="$home/laptop.sh" start --open
Icon=$home/icon.svg
Terminal=false
Categories=Network;
Actions=phone;wifi;wifi-off;stop;

[Desktop Action phone]
Name=Connect the attached phone
Exec="$home/laptop.sh" phone

[Desktop Action wifi]
Name=Allow phones over Wi-Fi
Exec="$home/laptop.sh" wifi on --open

[Desktop Action wifi-off]
Name=No longer over Wi-Fi
Exec="$home/laptop.sh" wifi off

[Desktop Action stop]
Name=Stop the server
Exec="$home/laptop.sh" stop
ENTRY
  systemctl --user daemon-reload
  ((was_running)) && systemctl --user start "$unit"
  say "Installed. Start it from the menu (\"kpui Server\") or with: $home/laptop.sh start --open"
  say "What it stores is in $home/data, with a backup of every day in $(backups_dir); settings are in $settings."
}

start_server() {
  local open=0 phone=1 option
  for option in "$@"; do
    case "$option" in
      --open) open=1 ;;
      --no-phone) phone=0 ;;
      *) fail "Unknown option: $option" ;;
    esac
  done
  [[ -f "$unit_file" ]] || fail "Not installed yet: scripts/laptop.sh install"
  if ! is_running; then
    if curl --silent --output /dev/null --max-time 2 "http://127.0.0.1:$(port)/"; then
      fail "Another program uses port $(port). Set KPUI_HTTP_PORT in $settings."
    fi
    systemctl --user start "$unit"
  fi
  local tries=0
  until curl --silent --fail --output /dev/null --max-time 2 "http://127.0.0.1:$(port)/readyz"; do
    if ((++tries >= 60)) || ! is_running; then fail "The server does not start; $home/laptop.sh logs says why."; fi
    sleep 0.5
  done
  say "The server runs at http://localhost:$(port)"
  home_network
  if ((phone)); then reach_phones; fi
  if ((open)); then
    xdg-open "$(address)" >/dev/null 2>&1 || say "Open $(address) in a browser."
  else
    say "Live view: $(address)"
  fi
}

case "${1:-}" in
  install) install_server ;;
  start) start_server "${@:2}" ;;
  phone) reach_phones ;;
  wifi) wifi "${@:2}" ;;
  stop)
    leave_phones
    systemctl --user stop "$unit"
    say "Stopped."
    ;;
  password)
    [[ $# -ge 2 ]] || fail "Whose? $home/laptop.sh password <username> [--totp-off]"
    admin reset-password "${@:2}"
    ;;
  backup) backup "${@:2}" ;;
  restore) if [[ $# -ge 2 ]]; then restore "$2"; else list_backups; fi ;;
  status) systemctl --user status --no-pager "$unit" ;;
  logs) journalctl --user --unit "$unit" --lines 100 --follow ;;
  uninstall)
    systemctl --user disable --now "$unit" 2>/dev/null || true
    rm -rf "$home/app" "$home/laptop.sh" "$home/icon.svg" "$unit_file" "$entry"
    systemctl --user daemon-reload
    say "Removed. What the server stored is still in $home/data; delete it by hand if you want to."
    ;;
  *)
    sed -n '2,/^set -e/{s/^# \{0,1\}//p}' "${BASH_SOURCE[0]}"
    exit 2
    ;;
esac
