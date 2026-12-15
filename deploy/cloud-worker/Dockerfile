FROM node:22-bookworm-slim AS node
FROM maven:3.9.11-eclipse-temurin-21
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/npm
RUN apt-get update && apt-get install -y --no-install-recommends git python3 ca-certificates curl \
    && rm -rf /var/lib/apt/lists/* \
    && node /usr/local/lib/node_modules/npm/bin/npm-cli.js install -g @openai/codex@0.177.4 \
    && curl -fsSL https://cursor.com/install -o /tmp/cursor-install.sh \
    && HOME=/opt/cursor-home bash /tmp/cursor-install.sh \
    && ln -sf /opt/cursor-home/.local/bin/agent /usr/local/bin/agent \
    && ln -sf /opt/cursor-home/.local/bin/cursor-agent /usr/local/bin/cursor-agent \
    && rm -f /tmp/cursor-install.sh \
    && command -v agent && command -v codex
ENV HOME=/tmp/relay-home CODEX_HOME=/auth MAVEN_CONFIG=/tmp/relay-m2 MAVEN_OPTS="-Xmx256m -XX:+UseSerialGC" JAVA_TOOL_OPTIONS="-Xmx256m -Duser.home=/tmp/relay-home -Dmaven.repo.local=/tmp/relay-m2"
WORKDIR /work
ENTRYPOINT ["codex"]
