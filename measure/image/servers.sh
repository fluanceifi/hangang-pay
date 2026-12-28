#!/bin/bash
# 플랫폼 서버(be)와 은행 서버(bank)를 빌드해 /out에 둔다.
set -e
mkdir -p /out
for server in be bank; do
  cd /src/$server
  rm -rf build .gradle # 내 PC 폴더를 넘겨받았을 때 거기서 빌드한 결과가 섞이지 않게 한다
  sh ./gradlew --no-daemon -q bootJar
  cp build/libs/*.jar /out/$server.jar
done
