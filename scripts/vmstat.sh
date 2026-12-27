#!/usr/bin/env bash
# Print install VM disk counters, CPU PC/EL and save a screenshot to $1 (optional).
R=$(cd "$(dirname "$0")/.." && pwd); S=$R/vm/qmp.sock; T=$(mktemp)
Q="python3 -I $R/scripts/qmp.py $S"
$Q cmd '{"execute":"query-blockstats"}' | python3 -c "import sys,ast; d=ast.literal_eval(sys.stdin.read())['return']; [print(x['device'], 'rd', x['stats']['rd_bytes']>>20, 'MB wr', x['stats']['wr_bytes']>>20, 'MB') for x in d if x['device'] in ('cd','sys')]"
$Q cmd '{"execute":"human-monitor-command","arguments":{"command-line":"info registers"}}' | grep -o "PC=[0-9a-f]*\|EL[0-9][a-z]" | head -2 | tr '\n' ' '; echo
[ -n "$1" ] && $Q cmd "{\"execute\":\"screendump\",\"arguments\":{\"filename\":\"$T\"}}" >/dev/null && sleep 1 && python3 -I $R/scripts/ppm2png.py $T "$1"
rm -f "$T"
