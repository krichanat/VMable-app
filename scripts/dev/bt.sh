#!/bin/bash
# bt.sh PID [frames]: where every thread of a program in Ubuntu is. gdb cannot find the libraries by
# itself (for the kernel the program is libvmrun.so), so it gets each one's place from /proc/PID/maps.
cd "$(dirname "$(readlink -f "$0")")/../.."
timeout 100 scripts/ush "cd /tmp; export DEBUGINFOD_URLS= P=$1; "'
awk "\$3 == \"00000000\" && \$6 ~ /^\// && !seen[\$6]++ {split(\$1, a, \"-\"); print a[1], \$6}" /proc/$P/maps | while read -r at f; do
    f=${f#/data/data/com.vmable.dev/files/u}; f=${f#/data/user/0/com.vmable.dev/files/u}
    [ "$(head -c 4 "$f" 2>/dev/null | tail -c 3)" = ELF ] && echo "add-symbol-file $f -o 0x$at"
done >bt.gdb
timeout 90 gdb -nx -batch -ex "set confirm off" -ex "set pagination off" -ex "set print frame-arguments scalars" -p $P -x bt.gdb -ex "thread apply all bt '"${2:-14}"'" 2>&1 |
    grep -vE "^\[New LWP|^add symbol|^Reading|^\(No debugging|^warning: |^$|^\[Thread debugging|^Using host|at 0x[0-9a-f]+$|\.text_addr"'
