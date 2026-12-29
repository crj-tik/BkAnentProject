#!/usr/bin/env bash
# 仅组合真实本地测试类，不增加任何服务编译依赖、外部服务、生产数据或部署。
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
: "${JAVA_HOME:?请指定 Java 17}"
M2=${MAVEN_REPO_LOCAL:-"$HOME/.m2/repository"}
LAUNCHER="$M2/org/junit/platform/junit-platform-launcher/1.12.2/junit-platform-launcher-1.12.2.jar"
BYTE_BUDDY="$M2/net/bytebuddy/byte-buddy-agent/1.17.5/byte-buddy-agent-1.17.5.jar"
test -f "$LAUNCHER" && test -f "$BYTE_BUDDY"
TEMP=$(mktemp -d)
trap 'rm -rf -- "$TEMP"' EXIT
cd "$ROOT"
# 先完成实际同源码 Agent/Customer Maven tests，使用其真实 test classpath；不查找无关目录。
CP=$(python3 - "$LAUNCHER" <<'PY'
import os,sys,xml.etree.ElementTree as ET
from pathlib import Path
reports=[
 Path("customer-service/target/surefire-reports/TEST-com.bkanent.customer.service.impl.CustomerMatchingA2aTest.xml"),
 Path("agent-service/target/surefire-reports/TEST-com.bkanent.agent.orchestration.SupervisorToolLoopGraphTest.xml"),
 Path("listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.a2a.ListingSnapshotWorkflowHttpTest.xml")]
paths=[]
for report in reports:
    root=ET.parse(report).getroot()
    assert int(root.get("failures","0"))==0 and int(root.get("errors","0"))==0
    cp=next(p.get("value") for p in root.find("properties") if p.get("name")=="surefire.test.class.path")
    for path in cp.split(os.pathsep):
        if path not in paths: paths.append(path)
paths.append(sys.argv[1])
assert all(Path(p).exists() for p in paths)
print(os.pathsep.join(paths))
PY
)
cat > "$TEMP/Customer43ComposedLauncher.java" <<'JAVA'
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
class Customer43ComposedLauncher {
    public static void main(String[] args) {
        var listener=new SummaryGeneratingListener();
        var request=LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClass("com.bkanent.customer.service.impl.CustomerMatchingA2aTest")).build();
        LauncherFactory.create().execute(request,listener);
        var summary=listener.getSummary();
        var output=new java.io.PrintWriter(System.out,true);
        summary.printTo(output);summary.printFailuresTo(output);
        if(summary.getTestsSucceededCount()!=1||summary.getTestsFailedCount()!=0) System.exit(1);
    }
}
JAVA
cd "$ROOT/customer-service"
"$JAVA_HOME/bin/java" -javaagent:"$BYTE_BUDDY" -Drecommendation13.composed=true "-Drecommendation21.composed=${RECOMMENDATION21_HISTORY:-false}" "-Drecommendation22.composed=${RECOMMENDATION22_FRESHNESS:-false}" "-Drecommendation31.composed=${RECOMMENDATION31_REGENERATION:-false}" "-Drecommendation32.composed=${RECOMMENDATION32_OFF_SALE:-false}" "-Drecommendation33.composed=${RECOMMENDATION33_RECOVERY:-false}" "-Drecommendation43.composed=${RECOMMENDATION43_FINAL:-false}" "-Dmaven.multiModuleProjectDirectory=$ROOT" --class-path "$CP" "$TEMP/Customer43ComposedLauncher.java"
