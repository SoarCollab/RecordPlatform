#!/usr/bin/env bash
# Builds a JDK 25 Project Leyden AOT cache (JEP 514) for a Spring Boot fat JAR.
# Usage: ./scripts/build-aot-cache.sh <app.jar> [output.aot] [extra-java-args...]
set -euo pipefail

if [ "$#" -lt 1 ]; then
  echo "Usage: $0 <app.jar> [output.aot] [extra-java-args...]" >&2
  exit 1
fi

APP_JAR="$1"
OUTPUT_AOT="${2:-${APP_JAR%.jar}.aot}"
shift
if [ "$#" -gt 0 ]; then
  shift
fi

if [ ! -f "$APP_JAR" ]; then
  echo "JAR not found: $APP_JAR" >&2
  exit 1
fi

echo "Training Project Leyden AOT cache: $APP_JAR -> $OUTPUT_AOT"
java -Dspring.context.exit=onRefresh \
  -XX:AOTCacheOutput="$OUTPUT_AOT" \
  "$@" \
  -jar "$APP_JAR"

echo "AOT cache generated at: $OUTPUT_AOT"
