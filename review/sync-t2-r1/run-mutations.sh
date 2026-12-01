#!/usr/bin/env bash
# Mutation checks of the sync-t2 review (kmptoolkit-storage test-only state-cell conversion).
# Each mutation must turn its target class red; a survivor is reported with its cause.
#   M1 FakeSecurityFramework.take(): fail on the 2nd decrement instead of the 1st  -> FfmMacKeychainLeakTest red
#   M2 SecretWipeRound8Test RecordingRandom: getAndUpdate instead of updateAndGet  -> survives (control below)
#   M3 AndroidKeyLookupBreakerR2Test PolicyKeyStore: constructor `failing` ignored -> AndroidKeyLookupBreakerR2Test red
#   M4 DesktopSecureStoreBreakerR7B6Test HookedFiles: run-once clear of beforeRead removed -> R7B6 red
#   M2-control: the same off-by-one on the PRE-conversion file (0ae74568) also survives, so M2's survival is a
#   pre-existing gap of the test, not power lost by the conversion.
# Usage: run-mutations.sh <log dir>. Restores the working tree afterwards.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
logs="${1:?log dir}"
cd "$root"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

git apply "$here/mutations-m1-m4.patch"
timeout 600 ./gradlew --console=plain --continue \
  :kmptoolkit-storage:jvmTestFfm --tests '*FfmMacKeychainLeakTest' \
  :kmptoolkit-storage:jvmTest --tests '*SecretWipeRound8Test' --tests '*DesktopSecureStoreBreakerR7B6Test' \
  :kmptoolkit-storage:testAndroidHostTest --tests '*AndroidKeyLookupBreakerR2Test' > "$logs/mut1.log" 2>&1
echo "EXIT=$?" >> "$logs/mut1.log"
git checkout -- kmptoolkit-storage

git apply "$here/mutation-m2-base-control.patch"
timeout 300 ./gradlew --console=plain :kmptoolkit-storage:jvmTest --tests '*SecretWipeRound8Test' > "$logs/mut2-base.log" 2>&1
echo "EXIT=$?" >> "$logs/mut2-base.log"
git checkout -- kmptoolkit-storage
