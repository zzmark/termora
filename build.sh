#!/usr/bin/env bash
set -euo pipefail

# 需要 zip/unzip

./gradlew :check-license
./gradlew classes -x test
./gradlew :jar :copy-dependencies :jlink
./gradlew :jpackage
./gradlew :dist
