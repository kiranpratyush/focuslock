#!/usr/bin/env bash
# Remove the lockdown (needs root, on purpose).
set -u
[[ $EUID -eq 0 ]] || { echo "run with sudo"; exit 1; }
chattr -i /etc/systemd/system/focuslock-lockdown.service /etc/polkit-1/rules.d/00-focuslock-lockdown.rules 2>/dev/null
rm -f /etc/polkit-1/rules.d/00-focuslock-lockdown.rules
systemctl disable focuslock-lockdown.service
systemctl kill focuslock-lockdown.service
systemctl --global disable focuslock-learn.timer 2>/dev/null
[[ -n ${SUDO_USER:-} ]] && systemctl --user -M "$SUDO_USER@" stop focuslock-learn.timer 2>/dev/null
chattr -i /usr/local/bin/focuslock-learn /etc/systemd/user/focuslock-learn.{service,timer} 2>/dev/null
rm -f /usr/local/bin/focuslock-learn /etc/systemd/user/focuslock-learn.{service,timer}
f=(/usr/local/sbin/focuslock-enforce /etc/pacman.d/hooks/00-focuslock-ban.hook /etc/pacman.d/hooks/00-focuslock-games.hook
   /etc/systemd/system/focuslock-lockdown.service /etc/NetworkManager/conf.d/99-focuslock-dns.conf
   /etc/{chromium,brave}/policies/managed/focuslock.json /etc/opt/{chrome,edge}/policies/managed/focuslock.json
   /etc/focuslock-lockdown/* /etc/hosts)
chattr -i "${f[@]}" 2>/dev/null
chattr -i /etc/NetworkManager/conf.d/20-omarchy-dns.conf 2>/dev/null
rm -f "${f[@]:0:9}"; rm -rf /etc/focuslock-lockdown /run/focuslock-lockdown /usr/local/bin/focuslock-x
sed -i '/^# >>> focuslock lockdown >>>$/,/^# <<< focuslock lockdown <<<$/d' /etc/hosts
nft delete table inet focuslock 2>/dev/null
systemctl daemon-reload; nmcli general reload dns-full
# Keep the learned sites, so a reinstall blocks them again.
find /var/lib/focuslock-lockdown -mindepth 1 ! -name learned.txt -delete 2>/dev/null
echo "Lockdown removed. Learned sites are kept in /var/lib/focuslock-lockdown/learned.txt."
