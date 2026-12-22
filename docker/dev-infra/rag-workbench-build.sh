#!/bin/sh
# 在工作台内从当前源码安装父 POM 和 common，不加载其它未挂载的 reactor 模块。
set -eu
cd /workspace
# 默认契约套件只使用本机缓存。自定义参数可用于单项迭代或补齐依赖。
if [ "$#" -eq 0 ]; then
    export MAVEN_ARGS="$MAVEN_ARGS -o"
    set -- -Dmaven.jar.forceCreation=true -Dtest=RagBusinessContractTest,RagLocalReplayTest,RagMemoryReplayTest,RagOfflineScoreTest,RrfFusionTest package
fi
mvn -N -f pom.xml install
# 重建 common 的归档，避免会话中断后把残缺的增量 jar 当作最新版本安装。
mvn -f common/pom.xml -Dmaven.test.skip=true -Dmaven.jar.forceCreation=true install
exec mvn -f rag-service/pom.xml "$@"
