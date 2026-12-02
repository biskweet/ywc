#!/usr/bin/env bash
# Builds the APK inside a Podman container; nothing Android-related is installed on the host.
# Usage: ./build.sh            -> run the unit tests, then build the release APK into ./out/
#        ./build.sh dev        -> run the unit tests, then build a quick APK (no R8, no lint) into ./out/ywc-dev.apk
#        ./build.sh test       -> run the unit tests only
#        ./build.sh clean      -> remove image + gradle cache volume
#        ./build.sh adb ...    -> adb from the container, with the USB devices and the project at /work
#                                 (e.g. ./build.sh adb install -r out/ywc.apk)
set -euo pipefail
cd "$(dirname "$0")"
IMAGE=ywc-android-build
VOLUME=ywc-gradle-cache

if [[ "${1:-}" == "clean" ]]; then
  podman rmi -f "$IMAGE" || true
  podman volume rm -f "$VOLUME" || true
  exit 0
fi

if [[ "${1:-}" == "adb" ]]; then
  shift
  tty=(); [[ -t 0 && -t 1 ]] && tty=(-t)
  # Only one adb server can hold the phone: while one runs (a logcat in another terminal, say),
  # commands go to it rather than to a second one that would wait for the phone forever.
  if podman container exists ywc-adb; then
    exec podman exec -i "${tty[@]}" -w /work ywc-adb adb "$@"
  fi
  podman image exists "$IMAGE" || podman build -t "$IMAGE" -f container/Containerfile container
  # The phone's key is kept in a volume, so it's only asked to allow debugging once.
  podman volume exists ywc-adb-keys || podman volume create ywc-adb-keys >/dev/null
  # --init: sh as the container's first process would ignore Ctrl-C.
  exec podman run --rm -i "${tty[@]}" --init --name ywc-adb --device /dev/bus/usb --group-add keep-groups \
    -v ywc-adb-keys:/root/.android -v "$PWD:/work:Z" -w /work \
    "$IMAGE" sh -c 'adb start-server >/dev/null 2>&1
      timeout 30 adb wait-for-device || { echo "No phone found: plug it in with USB debugging on, and allow this computer on the phone." >&2; adb devices -l >&2; exit 1; }
      exec adb "$@"' adb "$@"
fi

TASKS=(testReleaseUnitTest assembleRelease)
if [[ "${1:-}" == "dev" ]]; then
  TASKS=(testDevUnitTest assembleDev)
  shift
elif [[ "${1:-}" == "test" ]]; then
  # --rerun: run them even if nothing changed since they last passed (asked for, so wanted).
  TASKS=(testReleaseUnitTest --rerun)
  shift
fi

podman image exists "$IMAGE" || podman build -t "$IMAGE" -f container/Containerfile container
podman volume exists "$VOLUME" || podman volume create "$VOLUME"
# Keep one signing key in the project, so new builds install over old ones.
if [[ ! -f android/debug.keystore ]]; then
  podman run --rm -v "$PWD/android:/src:Z" "$IMAGE" keytool -genkeypair -v \
    -keystore /src/debug.keystore -storepass android -alias androiddebugkey -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi
podman run --rm \
  -v "$PWD/android:/src:Z" \
  -v "$VOLUME:/gradle-cache:Z" \
  "$IMAGE" gradle --no-daemon "${TASKS[@]}" "${@}"

if [[ " ${TASKS[*]} " == *" assembleDev "* ]]; then
  mkdir -p out
  cp android/app/build/outputs/apk/dev/app-dev.apk out/ywc-dev.apk
  echo "APK: $PWD/out/ywc-dev.apk"
  exit 0
fi
if [[ " ${TASKS[*]} " != *" assembleRelease "* ]]; then
  echo "Tests passed. Report: $PWD/android/app/build/reports/tests/testReleaseUnitTest/index.html"
  exit 0
fi

mkdir -p out
cp android/app/build/outputs/apk/release/app-release.apk out/ywc.apk
echo "APK: $PWD/out/ywc.apk"
