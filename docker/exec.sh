#!/bin/sh

chown -R "$PUID:$PGID" /usr/app

umask "$UMASK"

if command -v su-exec >/dev/null 2>&1; then
    exec su-exec "$PUID:$PGID" /run.sh
fi
exec setpriv --reuid="$PUID" --regid="$PGID" --clear-groups /run.sh
