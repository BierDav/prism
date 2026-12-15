#!/bin/sh
# usage: make_features.sh <seed> <scale>   (scale 1 = the full set)
cd "$(dirname "$0")"
W=${WAKE_WORK:-/tmp/prism-wake-word}
S=$1; K=${2:-1}
n() { python3 -c "print(int($1 * $K))"; }
run() { PYTHONHASHSEED=0 python3 features.py "$@" 2>&1 | grep -v Deprec; }
run train pos $(n 120000) $S &
run train adv $(n 60000) $((S+1)) &
run train late $(n 20000) $((S+2)) &
run train cut $(n 20000) $((S+3)) &
run train sent $(n 40000) $((S+4)) &
run train noise $(n 30000) $((S+5)) &
run val pos $(n 6000) $((S+6)) &
run val adv $(n 4000) $((S+7)) &
run val late $(n 2000) $((S+8)) &
run val cut $(n 2000) $((S+9)) &
run val sent $(n 4000) $((S+10)) &
run val noise $(n 2000) $((S+11)) &
wait
ls -la "$W/feats/"
