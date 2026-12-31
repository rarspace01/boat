#!/bin/bash
# Downloads the latest release and starts it, again after every end of boat (--once: only once, the Docker image leaves
# that to the restart policy of its container). The jar is only replaced if the new one matches the checksum of the
# release, otherwise the jar that is already there keeps running.
#
# The download doesn't have to wait for the end of boat: before a restart boat calls this script with --download
# (BOAT_UPDATE_SCRIPT), which puts the new jar next to the running one. A jar which is up to date isn't loaded again.
BASE_URL=${BOAT_RELEASE_URL:-https://github.com/rarspace01/boat/releases/latest/download}
# gives up on a connection which stalls for 30 s, not on a slow one
CURL=(curl -fsSL --connect-timeout 30 --speed-limit 1 --speed-time 30 --retry 1)

matches() {
    [ -f "$2" ] && echo "$1  $2" | sha256sum -c --status -
}

# Leaves the latest release in boat.jar.next, unless boat.jar is it. boat.jar isn't touched, boat may be running from it.
download() {
    local checksum part="boat.jar.part.$$"
    checksum=$("${CURL[@]}" "$BASE_URL/boat.jar.sha256" | cut -d' ' -f1)
    if ! [[ $checksum =~ ^[0-9a-f]{64}$ ]]; then
        echo "download of the checksum of boat.jar failed"
        return 1
    fi
    if matches "$checksum" boat.jar; then
        rm -f boat.jar.next
        return 0
    fi
    matches "$checksum" boat.jar.next && return 0
    # a name of its own: an interrupted --download may still be writing its file
    if "${CURL[@]}" -o "$part" "$BASE_URL/boat.jar" && matches "$checksum" "$part"; then
        mv "$part" boat.jar.next
    else
        echo "download or checksum verification of boat.jar failed"
        rm -f "$part"
        return 1
    fi
}

if [ "$1" = "--download" ]; then
    download
    exit
fi

BOAT_UPDATE_SCRIPT=$(realpath "$0")
export BOAT_UPDATE_SCRIPT
while :; do
    # left behind by a download which was killed
    rm -f boat.jar.part.*
    download
    # only a verified jar gets this name, it is also used if GitHub can't be reached now
    [ -f boat.jar.next ] && mv boat.jar.next boat.jar
    if [ -f boat.jar ]; then
        java -jar boat.jar
        status=$?
    else
        sleep 60
        status=1
    fi
    [ "$1" = "--once" ] && exit $status
done
