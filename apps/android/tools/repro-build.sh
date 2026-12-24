#!/usr/bin/env bash
# Reproducible release build check (Rscribe T8.19, 10 §8.4). Builds the release APK twice from clean, with
# SOURCE_DATE_EPOCH set to the commit's time, compares the two APKs' entries (signatures aside), writes the
# SBOM and a provenance statement. Exit 1 when the builds differ.
#
#   tools/repro-build.sh [out-dir]      (default build/repro; run from apps/android)
#
# Offline after the first run: Gradle's dependency cache and verification-metadata.xml pin every input.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT="${1:-build/repro}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
COMMIT="$(git rev-parse HEAD)"
export SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-$(git log -1 --format=%ct)}"
if [ -n "$(git status --porcelain -- . ':!build' ':!*/build')" ]; then
  echo "repro-build: the tree has uncommitted changes; the provenance would name the wrong commit" >&2
  [ "${REPRO_ALLOW_DIRTY:-0}" = 1 ] || exit 2
fi
APK=app-fieldcrew/build/outputs/apk/release/app-fieldcrew-release-unsigned.apk
GRADLE=(./gradlew --console=plain --no-build-cache --no-configuration-cache ${GRADLE_OFFLINE:+--offline})

for run in 1 2; do
  echo "repro-build: build $run of 2 (SOURCE_DATE_EPOCH=$SOURCE_DATE_EPOCH)"
  "${GRADLE[@]}" -q :app-fieldcrew:clean
  "${GRADLE[@]}" -q :app-fieldcrew:assembleRelease :app-fieldcrew:releaseSbom
  cp "$APK" "$OUT/build$run.apk"
done
cp app-fieldcrew/build/reports/sbom/release.cdx.json "$OUT/release.cdx.json"

status=0
python3 tools/apk-repro.py compare "$OUT/build1.apk" "$OUT/build2.apk" --report "$OUT/compare.json" || status=$?
BUILDER="$(printf '{"gradle":"%s","java":"%s"}' \
  "$(sed -n 's/^distributionUrl=.*gradle-\(.*\)-bin.zip/\1/p' gradle/wrapper/gradle-wrapper.properties)" \
  "$(java -version 2>&1 | head -1 | tr -d '"')")"
python3 tools/apk-repro.py provenance "$OUT/build1.apk" --sbom "$OUT/release.cdx.json" --commit "$COMMIT" \
  --source-date-epoch "$SOURCE_DATE_EPOCH" --builder "$BUILDER" --repro "$OUT/compare.json" \
  --material gradle/verification-metadata.xml --material gradle/wrapper/gradle-wrapper.properties \
  --material gradle/libs.versions.toml --out "$OUT/provenance.intoto.json"
exit $status
