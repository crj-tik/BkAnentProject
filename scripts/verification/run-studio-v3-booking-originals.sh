#!/usr/bin/env bash
# 原双域预约与回读。默认从限定测试取得类路径，也可复用同一隔离构建已核实的类路径。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
w="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-booking.XXXXXXXX")"
trap 'rm -rf -- "$w"' EXIT
if [[ -n "${STUDIO_V3_BOOKING_CP_FILE:-}" ]]; then cpv="$(cat "$STUDIO_V3_BOOKING_CP_FILE")"; else
 "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl customer-service,listing-master-service -am test \
  '-Dtest=StudioBookingTargetTest,StudioViewingAppointmentReadTest' -Dsurefire.failIfNoSpecifiedTests=false
 cpv="$(python3 - <<'PY'
from pathlib import Path
from xml.etree import ElementTree as E
import os
x=E.parse(next(Path('listing-master-service/target/surefire-reports').glob('TEST-*StudioViewingAppointmentReadTest.xml'))).getroot()
assert int(x.attrib['tests'])>=3 and all(int(x.attrib.get(k,'0'))==0 for k in ['errors','failures','skipped'])
print(os.pathsep.join([str(Path('customer-service/target/classes').resolve()),next(p.attrib['value'] for p in x.iter('property') if p.attrib.get('name')=='java.class.path')]))
PY
 )"
fi
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -parameters -cp "$cpv" -d "$w" scripts/verification/fixtures/viewing/StudioBooking{OriginalChain,WorkbenchFixture}.java
agentjar="$(printf '%s' "$cpv" | tr ':' '\n' | grep '/byte-buddy-agent-[0-9][^/]*\.jar$' | head -1)"
timeout 100s "${JAVA_HOME:+$JAVA_HOME/bin/}java" "-javaagent:$agentjar" -Xmx480m -XX:ActiveProcessorCount=2 -cp "$w:$cpv" com.bkanent.listing.rag.StudioBookingOriginalChain "$root" | tee "$w/booking.log"
grep -qx 'STUDIO_V3_BOOKING_FORMAL_TEMPORARY_ORIGINALS_H2_READBACK_DENIALS_OK' "$w/booking.log"
