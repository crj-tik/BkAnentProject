#!/usr/bin/env bash
set -euo pipefail;umask 077
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="${1:-${BK_V3_REPO:-}}";if [[ -z "$ROOT" ]];then ROOT="$(git -C "$HERE" rev-parse --show-toplevel)";fi
ROOT="$(cd "$ROOT" && pwd)"
BUILD="$("$HERE/prepare.sh" "$ROOT" --match)"
cleanup(){ python3 - "$BUILD" <<'PY2'
from pathlib import Path
import os,shutil,sys,tempfile
p=Path(sys.argv[1]).absolute();base=Path(os.environ.get("TMPDIR",tempfile.gettempdir())).resolve()
if not p.is_symlink() and p.parent.resolve()==base and p.name.startswith('bk-v3-customer-reference-freeze.') and p.is_dir() and not p.stat().st_mode&0o077:shutil.rmtree(p)
PY2
}
trap cleanup EXIT
CP="$(cat "$BUILD/classpath")"
BB="$(python3 - "$BUILD/classpath" <<'PY2'
from pathlib import Path
import os,sys
print(next(s for s in Path(sys.argv[1]).read_text().split(os.pathsep) if '/byte-buddy-agent/' in s and s.endswith('.jar')))
PY2
)"
OUT="${BK_V3_HTTP_FIXTURE_DIR:?需要新建的 0700 私有目录}"
OUT="$(cd "$OUT" && pwd)"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
printf '原 SDK 初始化后，本轮 ready 文件：%s/ready.json
' "$OUT"
CLOSURE=()
if [[ "${BK_V3_CUSTOMER_CLOSURE:-0}" == "1" ]];then CLOSURE=(-DstudioCustomerClosure.loopback=true);fi
cd "$BUILD/worktree/customer-service"
cat > "$BUILD/CustomerNativeMatchRunner.java" <<'JAVA'
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.*;
import org.junit.platform.launcher.listeners.*;
class CustomerNativeMatchRunner {
 public static void main(String[] args){
   var listener=new SummaryGeneratingListener();
   LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors
      .selectClass("com.bkanent.customer.service.impl.CustomerMatchingA2aTest")).build(),listener);
   var s=listener.getSummary();s.printTo(new java.io.PrintWriter(System.out,true));
   // 不打印可能含合成/授权请求的异常明细；原测试失败类和堆栈位置仅供本机定位。
   if(s.getTestsSucceededCount()!=1||s.getTestsFailedCount()!=0){
      for(var f:s.getFailures()){
        System.err.println(f.getException().getClass().getSimpleName());
        for(var frame:f.getException().getStackTrace())if(frame.getClassName().startsWith("com.bkanent."))System.err.println(frame);
      }
      System.exit(1);
   }
 }
}
JAVA
"$JAVA" -Xmx600m -XX:ActiveProcessorCount=2 -javaagent:"$BB" -DstudioCustomerMatch.loopback=true "${CLOSURE[@]}" \
    "-DstudioCustomerMatch.fixture=$OUT" "-Dmaven.multiModuleProjectDirectory=$BUILD/worktree" \
    -cp "$BUILD/classes:$CP" "$BUILD/CustomerNativeMatchRunner.java"
