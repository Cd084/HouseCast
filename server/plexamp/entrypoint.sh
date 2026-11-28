#!/bin/sh
set -eu

# Each Plexamp instance (one per Plex account) writes to its own FIFO.
FIFO=${HC_FIFO:-/snapfifo/plexamp}
sed "s#@FIFO@#$FIFO#" /etc/asound.conf.in > /etc/asound.conf

# snapserver creates the FIFO (mode=create). If Plexamp started first, ALSA's
# file plugin would create a regular file there instead and audio would never
# reach Snapcast, so wait for the real FIFO.
echo "Waiting for Snapcast FIFO at $FIFO ..."
while [ ! -p "$FIFO" ]; do
    if [ -e "$FIFO" ]; then
        echo "$FIFO exists but is not a FIFO; removing it so snapserver can recreate it"
        rm -f "$FIFO"
    fi
    sleep 1
done
echo "FIFO ready."

# First run: Plexamp reads PLEXAMP_CLAIM_TOKEN / PLEXAMP_PLAYER_NAME from the
# environment, signs in, and exits. Docker's restart policy then starts it
# again, already signed in. The token is single-use and only valid for 4 minutes.
exec node /plexamp/js/index.js
