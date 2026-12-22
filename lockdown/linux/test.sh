#!/usr/bin/env bash
# Checks which programs the enforcer would kill, and which learned sites it
# would take. Kills and blocks nothing, needs no root.
here=$(cd "$(dirname "$0")" && pwd)
SRC=$here/..
# Only the matching functions, not the enforcement loop.
eval "$(sed -n '/^list() {/,/^# Runs every 5/p' "$here/focuslock-enforce")"
load_banned
fails=0
t() { # t ban|ok <process name> <executable>
  local got=ok; is_banned "$2" "$3" && got=ban
  [[ $got == "$1" ]] || { echo "FAIL want=$1 got=$got: $2 | $3"; fails=$((fails + 1)); }
}
(( ${#names[@]} > 100 )) || { echo "FAIL the lists didn't load"; fails=1; }
W=/usr/lib/wine/x86_64-unix/wine-preloader
t ban re4.exe "$W"
t ban DOOMEternalx64v "$W"
t ban whatever.exe "$W"
t ban wineserver /usr/bin/wineserver
t ban lutris /usr/bin/python3
t ban steam /usr/bin/bash
t ban umu-run /usr/bin/python3
t ban moonlight /usr/bin/moonlight
t ban x /home/u/.local/share/Steam/compatibilitytools.d/GE/files/bin/foo
t ban x "/mnt/SteamApps/common/Some Game/game"
t ban firefox /usr/lib/firefox/firefox
t ban tor /usr/bin/tor
t ban torbrowser-laun /usr/bin/python3
t ban tor "/usr/bin/tor (deleted)"
t ok claude.exe /home/u/x/claude.exe   # some Linux tools are named .exe
t ok bun.exe /home/u/x/bun.exe
t ok brave /opt/brave-bin/brave
t ok spotify /opt/spotify/spotify      # music stays allowed
t ok bash /usr/bin/bash
t ok dolphin /usr/bin/dolphin          # KDE's file manager, not the emulator
t ok java /usr/bin/java
t ok nox /usr/bin/python3              # a Python tool
t ok guessing_game /home/u/rust/guessing_game/target/debug/guessing_game
t ok kworker/0:1 ""
t ok focuslock /usr/bin/python3

# Learned sites: only valid, non-allowed domains get in, and only once.
STATE=$(mktemp -d); RUN=$STATE/run; LEARNED=$STATE/learned.txt
trap 'rm -rf "$STATE"' EXIT
logger() { :; }
take_learned
printf '%s\n' "WWW.CatFlix.mov entertainment" "fmhy.net games" "mail.google.com adult" \
  "spotify.com entertainment" "bad domain entertainment" "x.com; rm -rf / adult" \
  "notreal.com ok" "pornsite.example adult" "catflix.mov entertainment" > "$RUN/learn-1"
ln -s /etc/passwd "$RUN/learn-2"
take_learned
want="catflix.mov fmhy.net pornsite.example"
got=$(learned | paste -sd' ')
[[ $got == "$want" ]] || { echo "FAIL learned: want '$want' got '$got'"; fails=$((fails + 1)); }
compgen -G "$RUN/learn-*" >/dev/null && { echo "FAIL learn-* files left in $RUN"; fails=$((fails + 1)); }
echo "fmhy.net" > "$STATE/allow"; SRC_SAVE=$SRC; SRC=$STATE; cp "$STATE/allow" "$SRC/learned-allow.txt"
got=$(learned | paste -sd' '); SRC=$SRC_SAVE
[[ $got == "catflix.mov pornsite.example" ]] || { echo "FAIL allow-listed site still learned: $got"; fails=$((fails + 1)); }

# Which connections are cut: the browsers', not other programs' or localhost ones.
got=$(browser_ports <<'EOF' | paste -sd' '
tcp ESTAB 0 0 192.168.0.5:40001 104.21.16.1:443 users:(("brave",pid=1,fd=2))
udp ESTAB 0 0 192.168.0.5%wlan0:40002 104.21.16.1:443 users:(("chromium",pid=1,fd=3))
tcp ESTAB 0 0 [2401::5]:40003 [2606:4700::1]:443 users:(("brave",pid=1,fd=4))
tcp ESTAB 0 0 127.0.0.1:40004 127.0.0.1:5173 users:(("brave",pid=1,fd=5))
tcp ESTAB 0 0 192.168.0.5:40005 160.79.104.10:443 users:(("claude",pid=2,fd=2))
EOF
)
[[ $got == "40001 40002 40003" ]] || { echo "FAIL connections to cut: $got"; fails=$((fails + 1)); }

(( fails == 0 )) && echo "lockdown matching: all passed"
exit $(( fails > 0 ))
