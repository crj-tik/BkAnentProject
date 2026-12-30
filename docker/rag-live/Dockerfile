FROM eclipse-temurin:17-jre-jammy@sha256:ec72ba5962b45ae4e7f96bfb5ebf6eeb34a488b967f937c8e14f0aaec688954f
ARG REVISION
ARG SOURCE
LABEL org.opencontainers.image.revision="${REVISION}" com.bkanent.rag.source="${SOURCE}"
COPY artifacts/ /app/
COPY launch.sh /app/launch.sh
RUN cd /app && sha256sum -c checksums && command -v curl && useradd -m -u 10001 app && mkdir runtime && chown app runtime
WORKDIR /app/runtime
USER app
ENTRYPOINT ["bash", "/app/launch.sh"]
