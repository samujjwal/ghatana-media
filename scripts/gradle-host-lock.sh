#!/bin/sh
set -eu

if [ "$#" -ne 1 ]; then
    echo "usage: gradle-host-lock.sh LOCK_FILE" >&2
    exit 2
fi
command -v flock >/dev/null 2>&1 || {
    echo "Media Gradle host locking requires the flock utility" >&2
    exit 2
}

exec flock --exclusive "$1" sh -c 'printf "LOCKED\n"; exec cat'
