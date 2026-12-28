#!/bin/bash
# 실제 MySQL에서 도는 동시성 시험을 /out/test에 모은다.
# 지금 코드 그대로(fixed)와, 조건이나 잠금을 하나씩 뺀 코드(variants/*.patch)를 따로 컴파일한다.
set -e
cd /src/be
find src -name '*.java' -exec sed -i 's/\r$//' {} + # 윈도우에서 받은 폴더도 패치가 맞게 줄 끝을 통일한다

compile() {
  sh ./gradlew --no-daemon -q testClasses
  mkdir -p /out/test/$1
  cp -r build/classes/java/main build/classes/java/test build/resources /out/test/$1/
}

sh ./gradlew --no-daemon -q -I /image/test-libs.gradle testLibs
compile fixed
for patch in /image/variants/*.patch; do
  name=$(basename $patch .patch)
  if patch -p2 --dry-run -sf < $patch; then
    patch -p2 -s < $patch
    compile $name
    patch -p2 -sR < $patch
  else
    echo "코드가 달라져 $name 비교는 건너뜁니다"
  fi
done
