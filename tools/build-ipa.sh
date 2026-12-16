#!/bin/bash
# Builds an UNSIGNED Release IPA for sideloading (SideStore/AltStore re-sign it with the
# installer's own Apple ID): build/ios/Cams.ipa. No Apple account or team needed here.
#
# With a server in local.properties the app embeds its values (server URLs, header): keep that
# IPA private. Without one the build is GENERIC (users enter their server in the app's Server
# settings; bundle id com.muthuraj.cams.public): that is what CI publishes. "Generic" is decided
# by Gradle (root build script, the same rule as the Android build) and read from the generated
# shared/build/generated/cams-ios/generic.txt. Locally a generic build is treated as a mistake
# unless --allow-unconfigured is given (or CI=true, as on GitHub Actions).
#
# Optional env: CAMS_BUILD_NUMBER (CFBundleVersion), CAMS_VERSION (CFBundleShortVersionString);
# default = the Xcode project's values.
set -euo pipefail
cd "$(dirname "$0")/.."
CONFIG=local.properties
EXTRA=()
./gradlew -q --no-configuration-cache :shared:generateIosLanHost
GENERIC=$(cat shared/build/generated/cams-ios/generic.txt)
if [ "$GENERIC" = "true" ]; then
  # generic builds get their own bundle id (never replaces a personal build on the same phone)
  EXTRA+=("PRODUCT_BUNDLE_IDENTIFIER=com.muthuraj.cams.public")
  if [ "${1:-}" = "--allow-unconfigured" ] || [ "${CI:-}" = "true" ]; then
    echo "Building a GENERIC app (no server in $CONFIG): users enter the server in Server settings" >&2
  else
    echo "ERROR: no server in $CONFIG: the IPA would be generic (no server URLs or access header)." >&2
    echo "       Fill it in from $CONFIG.sample, or pass --allow-unconfigured for a generic build." >&2
    exit 2
  fi
fi
if [ -n "${CAMS_BUILD_NUMBER:-}" ]; then EXTRA+=("CURRENT_PROJECT_VERSION=$CAMS_BUILD_NUMBER"); fi
if [ -n "${CAMS_VERSION:-}" ]; then EXTRA+=("MARKETING_VERSION=$CAMS_VERSION"); fi
DD=iosApp/build/dd-release
LOG=$(mktemp)
set +e
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Release \
  -sdk iphoneos -destination 'generic/platform=iOS' -derivedDataPath "$DD" \
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY= ${EXTRA[@]+"${EXTRA[@]}"} build >"$LOG" 2>&1
STATUS=$?
set -e
grep -E "error:|BUILD (SUCCEEDED|FAILED)" "$LOG" || true
if [ $STATUS -ne 0 ]; then
  echo "xcodebuild failed ($STATUS); last lines:" >&2
  tail -60 "$LOG" >&2
  rm -f "$LOG"
  exit $STATUS
fi
rm -f "$LOG"
APP="$DD/Build/Products/Release-iphoneos/Cams.app"
test -d "$APP"
STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$STAGE/Payload" build/ios
cp -R "$APP" "$STAGE/Payload/"
rm -f build/ios/Cams.ipa
(cd "$STAGE" && zip -qry - Payload) > build/ios/Cams.ipa
echo "build/ios/Cams.ipa ($(du -h build/ios/Cams.ipa | cut -f1))"
