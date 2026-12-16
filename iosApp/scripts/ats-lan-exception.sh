#!/bin/sh
# Xcode build phase: add an App Transport Security exception for exactly the plain-http LAN
# host from cams.lanUrl (written by Gradle :shared:generateIosLanHost during "Compile Kotlin
# Framework"), so no personal host is committed. Edits the built app's Info.plist.
# A generic build (no server baked in, e.g. CI; generic.txt from the same task) allows plain
# http everywhere instead: users type
# their own home network URL, often http on a LAN IP. NSAllowsArbitraryLoads is ignored while
# NSAllowsLocalNetworking is present, so that key is removed then.
set -e
HOST_FILE="$SRCROOT/../shared/build/generated/cams-ios/lan-http-host.txt"
PLIST="$TARGET_BUILD_DIR/$INFOPLIST_PATH"
PB=/usr/libexec/PlistBuddy
HOST=$(cat "$HOST_FILE" 2>/dev/null || true)
GENERIC=$(cat "$(dirname "$HOST_FILE")/generic.txt" 2>/dev/null || echo false)
$PB -c "Delete :NSAppTransportSecurity:NSExceptionDomains" "$PLIST" 2>/dev/null || true
$PB -c "Delete :NSAppTransportSecurity:NSAllowsArbitraryLoads" "$PLIST" 2>/dev/null || true
if [ "$GENERIC" = "true" ]; then
  $PB -c "Delete :NSAppTransportSecurity:NSAllowsLocalNetworking" "$PLIST" 2>/dev/null || true
  $PB -c "Add :NSAppTransportSecurity:NSAllowsArbitraryLoads bool true" "$PLIST"
  echo "ATS: generic build, http allowed"
  exit 0
fi
# (an incremental build may still have the generic variant's plist)
$PB -c "Add :NSAppTransportSecurity:NSAllowsLocalNetworking bool true" "$PLIST" 2>/dev/null || true
if [ -z "$HOST" ]; then
  echo "ATS: no plain-http LAN host configured"
  exit 0
fi
$PB -c "Add :NSAppTransportSecurity:NSExceptionDomains dict" "$PLIST"
$PB -c "Add :NSAppTransportSecurity:NSExceptionDomains:$HOST dict" "$PLIST"
$PB -c "Add :NSAppTransportSecurity:NSExceptionDomains:$HOST:NSExceptionAllowsInsecureHTTPLoads bool true" "$PLIST"
$PB -c "Add :NSAppTransportSecurity:NSExceptionDomains:$HOST:NSIncludesSubdomains bool false" "$PLIST"
echo "ATS: exception added for the LAN host"
