#!/bin/zsh
# Collect a PGO profile on the Thor and merge it into pgo/xemu.profdata.
#
#   android/tools/core-rebuild.sh generate    # instrumented APK
#   android/tools/pgo-collect.sh              # this: install, play, pull, merge
#   android/tools/core-rebuild.sh use         # optimised APK from the new profile
#
# Workload (C6, FINDINGS CN): Halo's benchmark slots 1/5/7 twice,
# then ~80 s cold boots of Halo 2, JSRF and Jade Empire. The instrumented build
# writes its counters every 10 s (pgo_dump in pgraph/vk/texture.c), one
# .profraw per process, because the app never exits normally.
# Needs the benchmark slots present and the screen awake. Turns
# bench_autocapture off for the run and restores it. DEV picks the device when
# adb sees more than one. Takes ~10 min. Loading states and force-stopping
# leave the HDD image needing a repair: back it up first.
set -u
ROOT=${0:A:h:h:h}
ADB=~/Library/Android/sdk/platform-tools/adb
B=${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/29.0.14206865}/toolchains/llvm/prebuilt/darwin-x86_64/bin
OUT=$ROOT/build/pgo-raw
a(){ $ADB ${DEV:+-s} ${DEV:-} "$@"; }
launch(){  # name: boot the library's first game containing it
  a shell am force-stop com.boxxy; a shell input keyevent KEYCODE_WAKEUP
  a shell "am start -n com.boxxy/.MainActivity --ez autolaunch true --es game '$1'" >/dev/null
}

[[ -f $ROOT/build/pgo-generate ]] ||
    { echo "build is not instrumented: run core-rebuild.sh generate first"; exit 1; }
a shell am force-stop com.boxxy
a install -r $ROOT/android/app/build/outputs/apk/release/app-release.apk | tail -1 |
    grep -q Success || { echo "install failed"; exit 1; }
a shell run-as com.boxxy rm -rf files/pgo
PREF=shared_prefs/main_prefs.xml
AUTOCAP=$(a shell run-as com.boxxy grep -c 'bench_autocapture.*true' $PREF)
a shell "run-as com.boxxy sed -i 's/name=\"bench_autocapture\" value=\"true\"/name=\"bench_autocapture\" value=\"false\"/' $PREF"

launch 'halo - combat'; sleep 40
for s in 1 5 7 1 5 7; do
  a shell input keyevent KEYCODE_WAKEUP
  a shell "am broadcast -a com.boxxy.action.BENCHMARK -p com.boxxy --ei slot $s --ei frames 450 >/dev/null"
  sleep 45
done
sleep 12                   # one more dump
for game in "halo 2" jet jade; do   # Halo 2, JSRF, Jade Empire
  launch $game; sleep 40; a shell input keyevent KEYCODE_WAKEUP; sleep 40
done
a shell am force-stop com.boxxy
[[ $AUTOCAP == 1* ]] && a shell "run-as com.boxxy sed -i 's/name=\"bench_autocapture\" value=\"false\"/name=\"bench_autocapture\" value=\"true\"/' $PREF"

rm -rf $OUT; mkdir -p $OUT
for f in $(a shell run-as com.boxxy ls files/pgo); do
  a exec-out run-as com.boxxy cat files/pgo/$f > $OUT/$f
done
# Every dump is appended to the file and holds the running totals, so merging
# the files as they are would count the start of each session once per dump.
# Keep each session's last complete dump.
python3 - $B/llvm-profdata $OUT <<'EOF' || exit 1
import glob, os, subprocess, sys
profdata, out = sys.argv[1:]
MAGIC = bytes.fromhex('8172666f72706cff')
for f in glob.glob(out + '/*.profraw'):
    data = open(f, 'rb').read()
    starts, i = [], data.find(MAGIC)
    while i >= 0:
        starts.append(i)
        i = data.find(MAGIC, i + 8)
    starts.append(len(data))
    for k in range(len(starts) - 2, -1, -1):
        last = f + '.last'
        open(last, 'wb').write(data[starts[k]:starts[k + 1]])
        if subprocess.run([profdata, 'show', last], capture_output=True).returncode == 0:
            break
    else:
        sys.exit(f'{f}: no complete dump')
    os.rename(last, f)
    print(f'{os.path.basename(f)}: dump {k + 1} of {len(starts) - 1}')
EOF
ls -la $OUT
$B/llvm-profdata merge -o $ROOT/pgo/xemu.profdata $OUT/*.profraw &&
    $B/llvm-profdata show $ROOT/pgo/xemu.profdata | head -3
a shell run-as com.boxxy rm -rf files/pgo
