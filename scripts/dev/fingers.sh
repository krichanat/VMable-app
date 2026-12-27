#!/bin/bash
# Swipe with several fingers on the tablet:  scripts/dev/fingers.sh MS X,Y:X,Y X,Y:X,Y X,Y:X,Y
cd "$(dirname "$0")"
SDK=$("$(dirname "$(readlink -f "$0")")/../sdk"); T=${VMABLE_TMP:-/tmp/vmable-dev}; J=${JAVA_HOME:-/snap/android-studio/current/jbr}
if [ ! -f $T/fingers.jar ] || [ Fingers.java -nt $T/fingers.jar ]; then
    mkdir -p $T/fingers
    "$J/bin/javac" -nowarn -source 11 -target 11 -cp "$(ls -d $SDK/platforms/android-*/android.jar | sort -V | tail -n 1)" -d $T/fingers Fingers.java 2>&1 | grep -v "^warning\|^[0-9]* warning" >&2
    PATH=$J/bin:$PATH "$(ls -d $SDK/build-tools/*/d8 | sort -V | tail -n 1)" --min-api 33 --output $T/fingers.jar $T/fingers/*.class
    ${ADB:-$SDK/platform-tools/adb} push $T/fingers.jar /data/local/tmp/vmable-fingers.jar >/dev/null
fi
exec ${ADB:-$SDK/platform-tools/adb} shell "CLASSPATH=/data/local/tmp/vmable-fingers.jar app_process / Fingers $*"
