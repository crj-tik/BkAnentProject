param()

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$jarPath = Join-Path $repoRoot 'rag-service\target\rag-service-1.0.0-SNAPSHOT.jar'
$probePath = Join-Path $PSScriptRoot 'RagRerankClientProbe.java'
$image = 'maven:3.9.9-eclipse-temurin-17'
# 仅在获准使用推理额度后执行，进程变量由密钥管理系统注入。
if ([string]::IsNullOrWhiteSpace($env:SILICONFLOW_API_KEY)) {
    throw 'SILICONFLOW_API_KEY is required for the live probe.'
}

if (-not (Test-Path -LiteralPath $jarPath)) {
    throw 'RAG runtime jar is missing. Build rag-service with the repository-local Maven settings first.'
}
if (-not (Test-Path -LiteralPath $probePath)) {
    throw 'RAG rerank probe source is missing.'
}
if (-not (docker image inspect $image 2>$null)) {
    throw 'The local JDK probe image is not available; this script never pulls images.'
}
$jarMount = (Resolve-Path -LiteralPath $jarPath).Path.Replace('\', '/')
$probeMount = (Resolve-Path -LiteralPath $probePath).Path.Replace('\', '/')
$containerScript = @'
set -eu
jar xf /input/rag.jar BOOT-INF/classes BOOT-INF/lib
test -d BOOT-INF/classes && test -d BOOT-INF/lib
mkdir -p classes
javac --release 17 -encoding UTF-8 -cp 'BOOT-INF/classes:BOOT-INF/lib/*' \
  -d classes /input/RagRerankClientProbe.java
exec java -Xms64m -Xmx256m -cp 'classes:BOOT-INF/classes:BOOT-INF/lib/*' \
  com.bkanent.rag.security.http.RagRerankClientProbe
'@

$dockerArgs = @(
    'run', '--rm', '--pull=never',
    '--network', 'bridge',
    '--read-only', '--cap-drop=ALL', '--security-opt', 'no-new-privileges',
    '--memory', '768m', '--pids-limit', '128',
    '--tmpfs', '/work:rw,nosuid,nodev,size=512m',
    '--mount', "type=bind,source=$jarMount,target=/input/rag.jar,readonly",
    '--mount', "type=bind,source=$probeMount,target=/input/RagRerankClientProbe.java,readonly",
    '--env', 'SILICONFLOW_API_KEY',
    '--workdir', '/work', '--entrypoint', 'sh', $image, '-eu', '-c', $containerScript
)

& docker @dockerArgs
if ($LASTEXITCODE -ne 0) {
    throw "RAG rerank client probe failed with exit code $LASTEXITCODE. The one-off runner was removed automatically."
}
Write-Output 'No project service containers were started; the bounded one-off runner was removed automatically.'
