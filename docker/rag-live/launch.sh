#!/bin/bash
set -eu
umask 077
cd /app
sha256sum --status -c checksums
case "$SERVICE_ARTIFACT" in
  agent-service-*|memory-service-*) launch=(-Dloader.path="/app/$SERVICE_ARTIFACT.ext.jar" -cp "/app/$SERVICE_ARTIFACT" org.springframework.boot.loader.launch.PropertiesLauncher) ;;
  auth-service-*|rag-service-*|listing-master-service-*) launch=(-jar "/app/$SERVICE_ARTIFACT") ;;
  *) exit 64 ;;
esac
# 每次启动的套接字和缓存只写入本容器的易失目录。
cd /app/runtime
exec java $JAVA_OPTS -Duser.home="$PWD" -Djava.io.tmpdir="$PWD" -Ddubbo.application.qos-enable=false "${launch[@]}"
