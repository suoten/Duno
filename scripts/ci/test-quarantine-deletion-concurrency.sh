#!/usr/bin/env bash
set -euo pipefail
export PGPASSWORD="${PGPASSWORD:-duno_ci_only}"
PSQL=(psql --host "${PGHOST:-localhost}" --username "${PGUSER:-duno}" --dbname "${PGDATABASE:-duno_migration_test}" --no-psqlrc --set ON_ERROR_STOP=1 --tuples-only --no-align)
probe="ci_quarantine_deletion_concurrency_probe"
holder_log="$(mktemp)"
contender_log="$(mktemp)"
cleanup() {
  psql --host "${PGHOST:-localhost}" --username "${PGUSER:-duno}" --dbname "${PGDATABASE:-duno_migration_test}" --set ON_ERROR_STOP=1 --command "DROP TABLE IF EXISTS public.$probe" >/dev/null 2>&1 || true
  rm -f "$holder_log" "$contender_log"
}
trap cleanup EXIT
"${PSQL[@]}" --command "DROP TABLE IF EXISTS public.$probe; CREATE TABLE public.$probe (request_id BIGINT NOT NULL, quarantine_id BIGINT NOT NULL, status VARCHAR(16) NOT NULL)"
"${PSQL[@]}" --command "CREATE UNIQUE INDEX ${probe}_request_uq ON public.$probe(request_id) WHERE status = 'PREPARING'; CREATE UNIQUE INDEX ${probe}_quarantine_uq ON public.$probe(quarantine_id) WHERE status = 'PREPARING'"
assert_concurrent_conflict() {
  local first="$1"
  local competing="$2"
  : > "$holder_log"
  : > "$contender_log"
  "${PSQL[@]}" --command "BEGIN; INSERT INTO public.$probe VALUES $first; SELECT pg_sleep(2); COMMIT" >"$holder_log" 2>&1 &
  local holder_pid=$!
  sleep 0.3
  set +e
  "${PSQL[@]}" --command "INSERT INTO public.$probe VALUES $competing" >"$contender_log" 2>&1
  local contender_status=$?
  set -e
  wait "$holder_pid"
  if [ "$contender_status" -eq 0 ] || ! grep -qi "duplicate key value violates unique constraint" "$contender_log"; then
    cat "$contender_log"
    echo "Expected concurrent unique-index conflict for $competing" >&2
    exit 1
  fi
}
assert_concurrent_conflict "(1001, 2001, 'PREPARING')" "(1001, 2002, 'PREPARING')"
assert_concurrent_conflict "(1002, 2003, 'PREPARING')" "(1003, 2003, 'PREPARING')"
"${PSQL[@]}" --command "INSERT INTO public.$probe VALUES (1004, 2004, 'FAILED'), (1004, 2004, 'PREPARING')"
retry_count=$("${PSQL[@]}" --command "SELECT COUNT(*) FROM public.$probe WHERE request_id = 1004 AND status = 'PREPARING'")
test "$retry_count" = "1"
lock_expression="((1146441807::bigint << 32) | (42::bigint & 4294967295))"
"${PSQL[@]}" --command "SELECT pg_advisory_lock($lock_expression); SELECT pg_sleep(2)" >"$holder_log" 2>&1 &
local_holder_pid=$!
sleep 0.3
lock_result=$("${PSQL[@]}" --command "SELECT pg_try_advisory_lock($lock_expression)")
wait "$local_holder_pid"
test "$lock_result" = "f"
echo "PostgreSQL quarantine deletion concurrency primitives passed."
