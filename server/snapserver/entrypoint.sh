#!/bin/sh
set -eu

# HC_STREAMS = "Name=fifo,Name2=fifo2"  (fifo is a file name in /snapfifo).
# Default: the built-in HouseCast player. Extra sources (e.g. a Spotify
# connect or AirPlay receiver writing its own FIFO) can be added here.
STREAMS=${HC_STREAMS:-HouseCast=housecast}
# Optional meta stream that plays the first active source, e.g. "All".
META=${HC_META_STREAM:-}
FMT=sampleformat=48000:16:2

sources=""
names=""
OLDIFS=$IFS
IFS=','
for entry in $STREAMS; do
    name=${entry%%=*}
    fifo=${entry#*=}
    sources="${sources}source = pipe:///snapfifo/${fifo}?name=${name}&mode=create&${FMT}
"
    names="${names}/${name}"
done
IFS=$OLDIFS
if [ -n "$META" ]; then
    sources="${sources}source = meta://${names}?name=${META}
"
fi

awk -v src="$sources" '{ if ($0 == "@SOURCES@") printf "%s", src; else print }' \
    /etc/snapserver.conf.in > /etc/snapserver.conf
echo "Snapcast sources:"
grep '^source' /etc/snapserver.conf
exec snapserver --config /etc/snapserver.conf
