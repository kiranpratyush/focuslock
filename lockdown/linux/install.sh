#!/usr/bin/env bash
# Install the FocusLock lockdown. Run: sudo bash lockdown/linux/install.sh
#   --no-budgets   no time budgets (removes installed ones): X stays fully blocked
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "run with sudo"; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)
user=${SUDO_USER:-}
budgets=1; [[ ${1:-} == --no-budgets ]] && budgets=0

echo "== removing escape-route packages"
for p in torbrowser-launcher tor firefox librewolf mullvad-browser-bin \
         qbittorrent transmission-gtk transmission-qt transmission-cli deluge ktorrent fragments rtorrent; do
  pacman -Q "$p" &>/dev/null && pacman -Rns --noconfirm "$p"
done

echo "== copying rules to /etc/focuslock-lockdown"
mkdir -p /etc/focuslock-lockdown
chattr -i /etc/focuslock-lockdown/* 2>/dev/null || true
cp "$here/../blocklist.txt" "$here/../blocklist-pc.txt" "$here/../mirror-tlds.txt" \
   "$here/../banned-apps.txt" "$here/../banned-paths.txt" "$here/../learned-allow.txt" /etc/focuslock-lockdown/
if (( budgets )); then
  cp "$here/../budgets.txt" /etc/focuslock-lockdown/
else
  rm -f /etc/focuslock-lockdown/budgets.txt /usr/local/bin/focuslock-x
fi
# Keep the browser extensions you already have; block installing new ones.
if [[ -n $user ]]; then
  home=$(getent passwd "$user" | cut -d: -f6)
  ls "$home"/.config/{chromium,BraveSoftware/Brave-Browser,google-chrome}/*/Extensions 2>/dev/null \
    | grep -E '^[a-p]{32}$' | sort -u > /etc/focuslock-lockdown/allowed-extensions.txt || true
fi
chattr +i /etc/focuslock-lockdown/*

echo "== installing enforcer, pacman hook, service"
chattr -i /usr/local/sbin/focuslock-enforce /etc/pacman.d/hooks/00-focuslock-ban.hook \
          /etc/pacman.d/hooks/00-focuslock-games.hook /etc/systemd/system/focuslock-lockdown.service 2>/dev/null || true
install -Dm755 "$here/focuslock-enforce" /usr/local/sbin/focuslock-enforce
(( budgets )) && install -Dm755 "$here/focuslock-x" /usr/local/bin/focuslock-x
install -Dm644 "$here/focuslock-ban.hook" /etc/pacman.d/hooks/00-focuslock-ban.hook
install -Dm644 "$here/focuslock-games.hook" /etc/pacman.d/hooks/00-focuslock-games.hook
install -Dm644 "$here/focuslock-lockdown.service" /etc/systemd/system/focuslock-lockdown.service
# The learner runs as you (it needs your browser history and your judge login).
chattr -i /usr/local/bin/focuslock-learn /etc/systemd/user/focuslock-learn.{service,timer} 2>/dev/null || true
install -Dm755 "$here/focuslock-learn" /usr/local/bin/focuslock-learn
install -Dm644 "$here/focuslock-learn.service" /etc/systemd/user/focuslock-learn.service
install -Dm644 "$here/focuslock-learn.timer" /etc/systemd/user/focuslock-learn.timer
chattr +i /usr/local/bin/focuslock-learn /etc/systemd/user/focuslock-learn.{service,timer}
chattr -i /etc/polkit-1/rules.d/00-focuslock-lockdown.rules 2>/dev/null || true
install -Dm644 "$here/focuslock-lockdown.rules" /etc/polkit-1/rules.d/00-focuslock-lockdown.rules
chattr +i /usr/local/sbin/focuslock-enforce /etc/pacman.d/hooks/00-focuslock-ban.hook \
          /etc/pacman.d/hooks/00-focuslock-games.hook /etc/systemd/system/focuslock-lockdown.service /etc/polkit-1/rules.d/00-focuslock-lockdown.rules
systemctl daemon-reload
systemctl enable focuslock-lockdown.service
systemctl start focuslock-lockdown.service
systemctl kill focuslock-lockdown.service   # restarts it (Restart=always) with the new script

/usr/local/sbin/focuslock-enforce once

echo "== starting the learner timer"
systemctl --global enable focuslock-learn.timer
if [[ -n $user ]]; then
  systemctl --user -M "$user@" daemon-reload 2>/dev/null
  systemctl --user -M "$user@" restart focuslock-learn.timer 2>/dev/null \
    || echo "   (it starts at your next login)"
fi
echo
echo "Done. Restart your browser, then check chrome://policy."
echo "Test: open youtube.com (blocked), run 'tor' (killed), 'resolvectl query pornhub.com'."
echo "Learner: 'focuslock-learn dry' shows what it would block; 'journalctl -t focuslock-learn' its runs."
