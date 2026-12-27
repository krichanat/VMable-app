#!/bin/bash
# caps.sh [SECONDS]: the highest clock Android allows each kind of core (GHz: 0-1, 2-4, 5-6, 7), whenever that changes. Only reads.
ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
$ADB shell 'o=; for i in $(seq 1 '$((${1:-1}*4))'); do n=$(cat /sys/devices/system/cpu/cpufreq/policy*/scaling_max_freq | tr "\n" " "); [ "$n" = "$o" ] || echo "$(date +%T) $n"; o=$n; sleep 0.25; done' | awk '{printf "%s  %.2f %.2f %.2f %.2f\n",$1,$2/1e6,$3/1e6,$4/1e6,$5/1e6}'
