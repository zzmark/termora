#!/usr/bin/env bash
set -euo pipefail

# 需要 zip/unzip

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LOCAL_PROPERTIES="${SCRIPT_DIR}/local.properties"
GRADLE_JAVA_ARGS=()

if [[ -f "$LOCAL_PROPERTIES" ]]; then
  while IFS= read -r raw_line || [[ -n "$raw_line" ]]; do
    line="${raw_line%$'\r'}"
    line="${line#"${line%%[![:space:]]*}"}"
    line="${line%"${line##*[![:space:]]}"}"
    [[ -z "$line" || "$line" == \#* || "$line" == !* || "$line" != *=* ]] && continue
    key="${line%%=*}"
    key="${key%"${key##*[![:space:]]}"}"
    key_lower="$(printf '%s' "$key" | tr '[:upper:]' '[:lower:]')"
    if [[ "$key_lower" == "java.home" ]]; then
      val="${line#*=}"
      val="${val#"${val%%[![:space:]]*}"}"
      val="${val%"${val##*[![:space:]]}"}"
      if [[ ( "$val" == \"*\" && "$val" == *\" ) || ( "$val" == \'*\' && "$val" == *\' ) ]]; then
        val="${val:1:${#val}-2}"
      fi
      val="${val//\\\\/\\}"
      if [[ -n "$val" ]]; then
        if [[ ! -d "$val" ]]; then
          echo "Configured java.home in local.properties does not exist: $val" >&2
          exit 1
        fi
        export JAVA_HOME="$val"
        export PATH="$JAVA_HOME/bin:$PATH"
        GRADLE_JAVA_ARGS=("-Dorg.gradle.java.home=$JAVA_HOME")
      fi
      break
    fi
  done < "$LOCAL_PROPERTIES"
fi

./gradlew "${GRADLE_JAVA_ARGS[@]}" :check-license
./gradlew "${GRADLE_JAVA_ARGS[@]}" classes -x test
./gradlew "${GRADLE_JAVA_ARGS[@]}" :jar :copy-dependencies :jlink
./gradlew "${GRADLE_JAVA_ARGS[@]}" :jpackage
./gradlew "${GRADLE_JAVA_ARGS[@]}" :dist
