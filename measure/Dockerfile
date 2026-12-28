# 고치기 전과 고친 뒤의 두 서버를 빌드해, 시험 도구와 한 이미지에 담는다.
# before, after는 compose.yaml이 넘겨주는 저장소 폴더다.

FROM eclipse-temurin:17-jdk AS build-before
COPY --from=before hangang-pay-be /src/be
COPY --from=before hangang-pay-bank /src/bank
COPY image/servers.sh /image/
RUN --mount=type=cache,target=/root/.gradle,sharing=locked bash /image/servers.sh

FROM eclipse-temurin:17-jdk AS build-after
RUN apt-get update && apt-get install -y --no-install-recommends patch && rm -rf /var/lib/apt/lists/*
COPY --from=after hangang-pay-be /src/be
COPY --from=after hangang-pay-bank /src/bank
COPY image /image
RUN --mount=type=cache,target=/root/.gradle,sharing=locked bash /image/servers.sh && bash /image/tests.sh

FROM node:22-bookworm-slim AS modules
WORKDIR /measure
COPY package.json package-lock.json ./
RUN npm ci --omit=dev

FROM eclipse-temurin:17-jre
WORKDIR /measure
COPY --from=modules /usr/local/bin/node /usr/local/bin/
COPY --from=grafana/k6:0.54.0 /usr/bin/k6 /usr/local/bin/
COPY --from=build-before /out ./before
COPY --from=build-after /out ./after
COPY --from=modules /measure/node_modules ./node_modules
COPY package.json ./
COPY src ./src
ENTRYPOINT ["node", "src/measure.mjs"]
