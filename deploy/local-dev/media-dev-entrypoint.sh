#!/bin/sh
set -eu

# The DEV_ONLY project-timeline adapter accepts loopback PostgreSQL URLs only.
# Keep this TCP bridge inside Media's private container namespace and forward
# it to the isolated Compose database; it publishes no additional port.
(
  while :; do
    /usr/bin/socat TCP-LISTEN:15432,bind=127.0.0.1,reuseaddr,fork TCP:db:5432
    sleep 1
  done
) &

exec /opt/media/bin/launcher
