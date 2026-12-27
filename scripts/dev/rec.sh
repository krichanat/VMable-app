#!/bin/bash
# [LOAD=n] rec.sh OUT.mp4 [seconds] [obs-profile-ini sed script]: OBS records a page that counts its pictures and plays a tone; rec.py reads
# the result. The microphone is muted meanwhile. OBS's settings are put back afterwards, except for what it saved of the scenes.
D=$(dirname "$(readlink -f "$0")") S=${2:-12}
[ "$("$D/touched.sh")" -gt 60 ] || { echo "someone is using the tablet"; exit 1; }
"$D/ui.sh" top 2>/dev/null | grep -q VmDisplayActivity || { echo "open Ubuntu's screen first: it is slow on purpose while nobody can see it"; exit 1; }
"$D/in.sh" $((S + 26)) "S=$S LOAD=${LOAD:-0} EDIT=$(printf %q "$3")"'
mkdir -p /tmp/rec; cd /tmp/rec; C=~/.config/obs-studio; P=$C/basic/profiles/Untitled; cp -a $C/user.ini user.ini; cp -a $P profile
sed -i "s,^FilePath=.*,FilePath=/tmp/rec,; s,^RecFilePath=.*,RecFilePath=/tmp/rec,; $EDIT" $P/basic.ini
cat > p.html <<H
<title>count</title><body style="margin:0;background:#234;overflow:hidden"><canvas id=c></canvas><script>
c.width=innerWidth;c.height=innerHeight;onresize=()=>{c.width=innerWidth;c.height=innerHeight};const g=c.getContext("2d");let n=0;
const a=new AudioContext(),o=a.createOscillator(),v=a.createGain();v.gain.value=.25;o.frequency.value=440;o.connect(v).connect(a.destination);o.start();
(function f(){n++;const w=c.width/16;g.fillStyle="#234";g.fillRect(0,0,c.width,c.height);
for(let i=0;i<16;i++){g.fillStyle=n>>i&1?"#fff":"#000";g.fillRect(i*w,c.height*.4,w,c.height*.2)}
for(let i=0;i<60;i++){g.fillStyle="hsl("+(i*6+n)+",80%,60%)";g.fillRect((i*97+n*9)%c.width,c.height*.65+i%9*40,70,30)}requestAnimationFrame(f)})()</script>
H
wpctl set-mute @DEFAULT_AUDIO_SOURCE@ 1
google-chrome --user-data-dir=/tmp/rec/p --no-first-run --no-default-browser-check --autoplay-policy=no-user-gesture-required --start-fullscreen --app=file:///tmp/rec/p.html >/dev/null 2>&1 & b=$!
sleep 4
obs --startrecording --minimize-to-tray --disable-shutdown-check >obs.log 2>&1 & o=$!
sleep 4; for ((i = 0; i < LOAD; i++)); do timeout $((S + 3)) sh -c "while :; do :; done" & done; sleep 1; t0=$(cat /proc/$(pgrep -xo obs)/stat | cut -d" " -f14,15); sleep $S; t1=$(cat /proc/$(pgrep -xo obs)/stat | cut -d" " -f14,15)
echo "$t0 $t1 $S" | awk "{printf \"obs: %d%% of a core\n\", (\$3+\$4-\$1-\$2)/\$5}"
kill -INT $(pgrep -xo obs); for i in {1..16}; do pgrep -x obs >/dev/null || break; sleep .5; done; kill $b; pkill -x obs
wpctl set-mute @DEFAULT_AUDIO_SOURCE@ 0
L=$(ls -t $C/logs/* | head -1); grep -E "vmable|encoder:|fps:|lag|skipp|Total|buffering|Recording St|Negot|Size:|rror" "$L" | cut -c1-170
cat user.ini > $C/user.ini; cat profile/basic.ini > $P/basic.ini; for f in $P/*; do [ -e profile/${f##*/} ] || rm "$f"; done
rm -rf p; ls -la *.mp4'
"$D/../nsh.py" 'cat u/tmp/rec/*.mp4; rm -r u/tmp/rec' > "$1"
