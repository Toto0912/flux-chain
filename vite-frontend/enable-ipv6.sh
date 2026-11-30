#!/bin/sh
set -eu
dir=/tmp/fluxchain-listen
mkdir -p "$dir"
if grep -q . /proc/net/if_inet6 2>/dev/null; then
    printf '%s\n' 'listen [::]:80 ipv6only=on;' > "$dir/ipv6.conf"
else
    rm -f "$dir/ipv6.conf"
fi
