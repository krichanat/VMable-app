#!/bin/sh
# Builds the app and runs its unit tests without filling the PC's memory: it does not begin when little is free, and it has a
# limit of its own, so that Linux ends the build and not the programs of whoever is working here. build.sh [GRADLE TASKS]
cd "$(dirname "$0")/../../android" || exit
free=$(awk '/MemAvailable/ { print int($2 / 1024) }' /proc/meminfo)
[ "$free" -ge 4500 ] || { echo "Only $free MB of memory are free, the build may need 4000. Close something first." >&2; exit 1; }
[ $# -gt 0 ] || set -- assembleDebug testDebugUnitTest
JAVA_HOME=${JAVA_HOME:-/snap/android-studio/current/jbr} exec systemd-run --user --scope --quiet -p MemoryMax=4G -p MemorySwapMax=512M \
    nice -n 19 ./gradlew -q "$@"
