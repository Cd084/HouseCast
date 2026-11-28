#!/bin/sh
set -eu

# HC_STREAMS = "Name=fifo,Name2=fifo2"  (fifo is a file name in /snapfifo)
# e.g. "cd084=plexamp,1Family=plexamp-family"
STREAMS=${HC_STREAMS:-Plexamp=plexamp}
META=${HC_META_STREAM:-HouseCast}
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
# The meta stream plays the first active source in the list.
sources="${sources}source = meta://${names}?name=${META}
"

awk -v src="$sources" '{ if ($0 == "@SOURCES@") printf "%s", src; else print }' \
    /etc/snapserver.conf.in > /etc/snapserver.conf
echo "Snapcast sources:"
grep '^source' /etc/snapserver.conf
exec snapserver --config /etc/snapserver.conf
