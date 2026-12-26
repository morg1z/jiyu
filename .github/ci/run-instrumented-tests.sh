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
# 1) hlavni suite BEZ com.haise.jiyu.source a GoogleWebMatrixOnDeviceTest = blocking gate
#    (translate proby, UI smoke, Room, offline modely)
# 2) zive sitove testy (non-blocking):
#    - com.haise.jiyu.source: scrapeuje ZIVE weby (comix.to pres WebView) z datacenter
#      runneru, Cloudflare obcas serviruje challenge misto obsahu (backlog E4b)
#    - GoogleWebMatrixOnDeviceTest: vola zive neautentizovane Google Translate API
#      (sam v KDoc uvadi, ze datacenter IP dostava 429) - opakovane shazovalo cista PR
# Vysledky vsech behu se zachovaji v junit xml (live soubory suffix -live / -live-gt).
set +e

# Perf observabilita (B0): ring buffer main je defaultne maly a 20min beh instrumented
# suite ho pretese - v behu 51028146775 z nej prezilo jen prvni minuty okno a ScenarioPerf
# radky se ztratily. Zvetsime PRED zacatkem testu, at cely beh prezije do dumpu na konci.
adb logcat -G 4M 2>/dev/null || true

./gradlew connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.notPackage=com.haise.jiyu.source \
  -Pandroid.testInstrumentationRunnerArguments.notClass=com.haise.jiyu.translate.GoogleWebMatrixOnDeviceTest \
  --stacktrace
MAIN_RC=$?

rm -rf /tmp/results-main /tmp/results-live-source /tmp/results-live-gt
cp -r app/build/outputs/androidTest-results/connected /tmp/results-main 2>/dev/null || true

./gradlew connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.package=com.haise.jiyu.source \
  --stacktrace
LIVE_RC=$?

if [ $LIVE_RC -ne 0 ]; then
  echo "::warning::Live source tests (com.haise.jiyu.source) failed - environmental flake: CF-challenged live scraping from datacenter runners, non-blocking by design (backlog E4b)"
fi

mkdir -p /tmp/results-live-source
find app/build/outputs/androidTest-results/connected -type f -name '*.xml' \
  -exec sh -c 'for f; do cp "$f" "/tmp/results-live-source/$(basename "${f%.xml}-live.xml")"; done' _ {} + 2>/dev/null || true

./gradlew connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.haise.jiyu.translate.GoogleWebMatrixOnDeviceTest \
  --stacktrace
GT_RC=$?

if [ $GT_RC -ne 0 ]; then
  echo "::warning::Live Google Translate matrix test (GoogleWebMatrixOnDeviceTest) failed - environmental flake: datacenter IP rate-limited by Google Translate, non-blocking by design"
fi

mkdir -p /tmp/results-live-gt
find app/build/outputs/androidTest-results/connected -type f -name '*.xml' \
  -exec sh -c 'for f; do cp "$f" "/tmp/results-live-gt/$(basename "${f%.xml}-live-gt.xml")"; done' _ {} + 2>/dev/null || true

rm -rf app/build/outputs/androidTest-results/connected
mkdir -p app/build/outputs/androidTest-results/connected/live-source app/build/outputs/androidTest-results/connected/live-gt
cp -r /tmp/results-main/. app/build/outputs/androidTest-results/connected/ 2>/dev/null || true
cp /tmp/results-live-source/*.xml app/build/outputs/androidTest-results/connected/live-source/ 2>/dev/null || true
cp /tmp/results-live-gt/*.xml app/build/outputs/androidTest-results/connected/live-gt/ 2>/dev/null || true

# Perf vysledky (B0): ScenarioPerf/LibraryPerf loguji mereni do logcatu (buffer 4M
# navizeny na zacatku scriptu, takze cely beh prezije) a tenhle dump je jediny a
# dostatecny transport - overeno end-to-end CI behy 51028146775+51033328952.
# Souborovy jsonl kanal byl vyrazen: na API 34 emulatoru scoped storage schova
# /sdcard/Android/data i shellu (ls = ENOENT) a run-as pull produkoval 0 bajtu -
# dva behy dokazaly, ze je transport na emulatoru strukturalne mrtvy. Logcat nese
# 100% dat, takze souborovy zapis netreba ani v testu.
mkdir -p perf-results
adb logcat -d -s LibraryPerf:I ScenarioPerf:I PerfSeed:I > perf-results/perf_logcat.txt 2>/dev/null || true

# gate je vyhradne hlavni suite
exit $MAIN_RC
