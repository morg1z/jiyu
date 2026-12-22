#!/usr/bin/env bash
# Orchestrace instrumented testu pro CI (E4b karantena live source testu).
#
# Proc repo script a ne inline YAML: reactivecircus/android-emulator-runner spousti
# kazdy RADKOK `script:` jako separatni `sh -c` invokaci - promenne se mezi radky
# neprenaseji a jakakoli exit-code logika v inline scriptu je mrtva (overeno na
# behu 50835233068: hlavni suite prosila 67/67, ale step failnul, protoze
# MAIN_RC=$? bezelo v cizim shellu). Jeden prikaz `bash script.sh` = jeden shell.
#
# Logika karanteny:
# 1) hlavni suite BEZ com.haise.jiyu.source = blocking gate (translate proby, UI smoke)
# 2) jen com.haise.jiyu.source = non-blocking - scrapeuje ZIVE weby (comix.to pres
#    WebView) z datacenter runneru, Cloudflare obcas serviruje challenge misto obsahu
#    = environmental flake bez signalu o diffu (blokovalo #72, #80)
# Vysledky obou behu se zachovaji v junit xml (live soubory suffix -live).
set +e

# Perf observabilita (B0): ring buffer main je defaultne maly a 20min beh instrumented
# suite ho pretese - v behu 51028146775 z nej prezilo jen prvni minuty okno a ScenarioPerf
# radky se ztratily. Zvetsime PRED zacatkem testu, at cely beh prezije do dumpu na konci.
adb logcat -G 4M 2>/dev/null || true

./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.notPackage=com.haise.jiyu.source --stacktrace
MAIN_RC=$?

rm -rf /tmp/results-main
cp -r app/build/outputs/androidTest-results/connected /tmp/results-main 2>/dev/null || true

./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.package=com.haise.jiyu.source --stacktrace
LIVE_RC=$?

if [ $LIVE_RC -ne 0 ]; then
  echo "::warning::Live source tests (com.haise.jiyu.source) failed - environmental flake: CF-challenged live scraping from datacenter runners, non-blocking by design (backlog E4b)"
fi

# live xml prejmenuj, at je kopirovani hlavnich vysledku zpet nepremaze -
# v reportu jsou pak obe sady (junit xml nezavisi na nazvu souboru)
for f in app/build/outputs/androidTest-results/connected/*.xml; do
  [ -e "$f" ] && mv "$f" "${f%.xml}-live.xml"
done
cp -r /tmp/results-main/* app/build/outputs/androidTest-results/connected/ 2>/dev/null || true

# Perf vysledky (B0): ScenarioPerfTest appenduje mereni do perf_results.jsonl v filesDir
# appky - logcat v CI nikdo necte a emulator umira s timto stepem, takze se soubor tahne
# pres adb run-as (debug build = com.haise.jiyu.debug) do perf-results/ pro artifact
# upload. Best-effort: stary klient bez perf testu soubor nema a pull tiše selze.
# Bonus: dump perf logcat tagu (LibraryPerf zapisuje jen tam) - ring buffer moze byt
# za dlouheho behu prepsany, proto je tenhle kanal jen doplnkovy.
mkdir -p perf-results
# Primarni kanal: externi app-specific dir - cistelny primo shell-em, zadny run-as.
# Diagnostika ls + stderr NESTIUME - minule behy selhaly potichu a prazdny soubor
# se nedal rozlisit od chybejiciho souboru na zarizeni.
echo "--- perf external dir listing:"
adb shell ls -la /sdcard/Android/data/com.haise.jiyu.debug/files/ 2>&1 || true
adb shell cat /sdcard/Android/data/com.haise.jiyu.debug/files/perf_results.jsonl > perf-results/perf_results.jsonl 2>&1 || true
# fallback interni filesDir pres run-as (starsi klient / null externi dir)
if [ ! -s perf-results/perf_results.jsonl ]; then
  adb shell run-as com.haise.jiyu.debug cat /data/data/com.haise.jiyu.debug/files/perf_results.jsonl >> perf-results/perf_results.jsonl 2>&1 || true
fi
adb logcat -d -s LibraryPerf:I ScenarioPerf:I PerfSeed:I > perf-results/perf_logcat.txt 2>/dev/null || true

# gate je vyhradne hlavni suite
exit $MAIN_RC
