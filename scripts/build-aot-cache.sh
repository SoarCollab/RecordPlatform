#!/usr/bin/env bash
# Builds a JDK 25 Project Leyden AOT cache (JEP 514) for a Spring Boot fat JAR.
# Usage: ./scripts/build-aot-cache.sh <app.jar> [output.aot] [extra-java-args...]
set -euo pipefail

if [ "$#" -lt 1 ]; then
  echo "Usage: $0 <app.jar> [output.aot] [extra-java-args...]" >&2
  exit 1
fi

APP_JAR="$1"
shift

if [ "$#" -gt 0 ] && [[ "$1" != -* ]]; then
  OUTPUT_AOT="$1"
  shift
else
  OUTPUT_AOT="${APP_JAR%.jar}.aot"
fi

if [ ! -f "$APP_JAR" ]; then
  echo "JAR not found: $APP_JAR" >&2
  exit 1
fi

cleanup_partial() {
  rm -f "$OUTPUT_AOT"
}
trap cleanup_partial ERR INT TERM

echo "Training Project Leyden AOT cache: $APP_JAR -> $OUTPUT_AOT"
TRAIN_CMD=(java -Dspring.context.exit=onRefresh -XX:AOTCacheOutput="$OUTPUT_AOT" "$@" -jar "$APP_JAR")
if command -v timeout >/dev/null 2>&1; then
  timeout "${AOT_TRAINING_TIMEOUT:-180}" "${TRAIN_CMD[@]}"
else
  "${TRAIN_CMD[@]}"
fi

if [ ! -s "$OUTPUT_AOT" ]; then
  echo "AOT cache file was not produced: $OUTPUT_AOT" >&2
  rm -f "$OUTPUT_AOT"
  exit 1
fi

trap - ERR INT TERM
echo "AOT cache generated at: $OUTPUT_AOT"
