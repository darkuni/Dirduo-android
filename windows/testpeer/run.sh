#!/bin/bash
# Builds and starts the stand-in phone: run.sh <work folder> <port>. Needs java and kotlinc.
set -e
cd "$(dirname "$0")/../.."
W=$1; K=${KOTLINC:-kotlinc}; S=app/src/main/java/com/monroeworld/dirduo
mkdir -p "$W/phone"; [ -f "$W/control" ] || echo FULL > "$W/control"
[ -f "$W/peer.jar" ] || "$K" windows/testpeer/TestPeer.kt $S/vfs/FileSystem.kt $S/vfs/Jail.kt $S/pair/Tls.kt $S/pair/Protocol.kt $S/pair/PeerServer.kt -include-runtime -d "$W/peer.jar" 2>&1 | grep -E "error:" || true
[ -f "$W/k.p12" ] || keytool -genkeypair -alias me -keyalg EC -groupname secp256r1 -dname CN=t -validity 3650 -storetype PKCS12 -keystore "$W/k.p12" -storepass secret 2>/dev/null
export LC_ALL=C.UTF-8
exec java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -cp "$W/peer.jar" TestPeerKt "$W/phone" "$W/k.p12" "$2" "$W/control"
