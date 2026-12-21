#!/bin/sh
# 在工作台内从当前源码安装父 POM 和 common，不加载其它未挂载的 reactor 模块。
set -eu
cd /workspace
mvn -N -f pom.xml install
# 重建 common 的归档，避免会话中断后把残缺的增量 jar 当作最新版本安装。
mvn -f common/pom.xml -Dmaven.test.skip=true -Dmaven.jar.forceCreation=true install
# 默认运行无需外部服务的融合单测并生成可执行 jar；也可传入其它 rag 模块的 Maven 目标。
if [ "$#" -eq 0 ]; then
    set -- -Dtest=RrfFusionTest package
fi
exec mvn -f rag-service/pom.xml "$@"
