#!/usr/bin/env bash
# Crash points C1–C6 (DESIGN §10). Starts CrashDemo and sends kill -9 once it reaches the point.
# An in-process exception is not a substitute: it still runs finally blocks and returns connections.
#
# Delivery after recovery is at-least-once. The consumer dedupes by event_id. This is not
# exactly-once.
#
# Required environment:
#   CRASH_POINT          C1, C2, C3, C4, C5 or C6
#   CRASH_EVENT_ID       uuid the demo inserts (C1, C2) or that is already pending (C3–C6)
#   CRASH_AGGREGATE_ID   uuid stored on the outbox row
#   DB_URL DB_USER DB_PASSWORD
#   CLASSPATH            application plus its dependencies
#   JAVA_HOME            optional; otherwise `java` on PATH
set -euo pipefail

point="${CRASH_POINT:?}"
case "$point" in
  C1|C2|C3|C4|C5|C6) ;;
  *) echo "CRASH_POINT must be C1, C2, C3, C4, C5 or C6" >&2; exit 2 ;;
esac

ready="$(mktemp)"
argfile="$(mktemp)"
trap 'rm -f "$ready" "$argfile"' EXIT
export CRASH_READY_FILE="$ready"

java_bin="${JAVA_HOME:-}/bin/java"
if [[ ! -x "$java_bin" ]]; then
  java_bin="$(command -v java)"
fi

printf '%s\n' "-Dorg.jooq.no-logo=true" "-Dorg.jooq.no-tips=true" "-cp" "${CLASSPATH:?}" > "$argfile"
"$java_bin" @"$argfile" io.paymentslab.outbox.CrashDemo &
child=$!

reached=0
for _ in $(seq 1 600); do
  if [[ -s "$ready" ]]; then
    reached=1
    break
  fi
  if ! kill -0 "$child" 2>/dev/null; then
    echo "crash demo exited before reaching $point" >&2
    wait "$child" || true
    exit 1
  fi
  sleep 0.1
done

if [[ "$reached" -ne 1 ]]; then
  echo "timed out waiting for $point" >&2
  kill -9 "$child" 2>/dev/null || true
  wait "$child" || true
  exit 1
fi

# set -e would treat the killed child as a failed command. The kill is the point of this script.
set +e
kill -9 "$child"
wait "$child"
set -e
echo "killed $point (pid $child)"
