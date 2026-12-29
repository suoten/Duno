#!/usr/bin/env bash
set -euo pipefail
export PGPASSWORD="${PGPASSWORD:-duno_ci_only}"
PSQL=(psql --host "${PGHOST:-localhost}" --username "${PGUSER:-duno}" --dbname "${PGDATABASE:-duno_migration_test}" --no-psqlrc --quiet --set ON_ERROR_STOP=1 --tuples-only --no-align)
probe="ci_quarantine_deletion_concurrency_probe"
reconcile_probe="ci_quarantine_deletion_reconcile_probe"
holder_log="$(mktemp)"
contender_log="$(mktemp)"
cleanup() {
  if [ -n "${crash_pid:-}" ]; then kill -9 "$crash_pid" 2>/dev/null || true; wait "$crash_pid" 2>/dev/null || true; fi
  if [ -n "${reconcile_pid:-}" ]; then kill -9 "$reconcile_pid" 2>/dev/null || true; wait "$reconcile_pid" 2>/dev/null || true; fi
  psql --host "${PGHOST:-localhost}" --username "${PGUSER:-duno}" --dbname "${PGDATABASE:-duno_migration_test}" --set ON_ERROR_STOP=1 --command "DROP TABLE IF EXISTS public.$probe; DROP TABLE IF EXISTS public.$reconcile_probe" >/dev/null 2>&1 || true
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

# Kill a real PostgreSQL client while it owns both an advisory lock and an
# uncommitted row. PostgreSQL releases the lock and rolls back when its active
# statement returns and the server observes the disconnected client.
crash_app="ci-quarantine-crash-${BASHPID}"
crash_log="$(mktemp)"
crash_lock=880042
(
  exec env PGAPPNAME="$crash_app" "${PSQL[@]}" --command "
    BEGIN;
    INSERT INTO public.$probe VALUES (9001, 9001, 'PREPARING');
    SELECT pg_advisory_lock($crash_lock);
    SELECT pg_sleep(3);
    COMMIT
  "
) >"$crash_log" 2>&1 &
crash_pid=$!
lock_ready=0
for _ in $(seq 1 100); do
  held=$("${PSQL[@]}" --command "SELECT COUNT(*) FROM pg_locks WHERE locktype='advisory' AND classid=0 AND objid=$crash_lock AND objsubid=1 AND granted")
  if [ "$held" = "1" ]; then
    lock_ready=1
    break
  fi
  if ! kill -0 "$crash_pid" 2>/dev/null; then
    cat "$crash_log"
    echo "Crash-test PostgreSQL holder exited before acquiring its lock" >&2
    exit 1
  fi
  sleep 0.1
done
backend_pid=$("${PSQL[@]}" --command "SELECT pid FROM pg_stat_activity WHERE application_name='$crash_app' AND state='active' AND query LIKE '%pg_sleep(3)%' LIMIT 1")
if [ -z "$backend_pid" ]; then
  echo "Could not locate the PostgreSQL backend for the crash-test client" >&2
  exit 1
fi
if [ "$lock_ready" -ne 1 ]; then
  kill -9 "$crash_pid" 2>/dev/null || true
  wait "$crash_pid" 2>/dev/null || true
  cat "$crash_log"
  echo "Timed out waiting for crash-test PostgreSQL advisory lock" >&2
  exit 1
fi
echo "Crash injection: terminating PostgreSQL client pid=$crash_pid"
ps -o pid,ppid,comm,args -p "$crash_pid" || true
kill -9 "$crash_pid"
wait "$crash_pid" 2>/dev/null || true
echo "Crash injection: PostgreSQL client process reaped"
crash_pid=""
echo "Crash injection: terminating PostgreSQL backend pid=$backend_pid"
terminated=$("${PSQL[@]}" --command "SELECT pg_terminate_backend($backend_pid)")
test "$terminated" = "t"
rm -f "$crash_log"
released="f"
for _ in $(seq 1 100); do
  released=$("${PSQL[@]}" --command "SELECT pg_try_advisory_lock($crash_lock)")
  [ "$released" = "t" ] && break
  sleep 0.1
done
test "$released" = "t"
echo "Crash injection: PostgreSQL backend terminated; advisory lock released"
rolled_back="1"
for _ in $(seq 1 100); do
  rolled_back=$("${PSQL[@]}" --command "SELECT COUNT(*) FROM public.$probe WHERE request_id=9001")
  [ "$rolled_back" = "0" ] && break
  sleep 0.1
done
test "$rolled_back" = "0"
echo "Crash injection: uncommitted database transaction rolled back"

# Exercise stale recovery with the same session advisory-lock key and conditional heartbeat update.
"${PSQL[@]}" --command "CREATE TABLE public.$reconcile_probe (execution_id BIGINT PRIMARY KEY, status VARCHAR(16) NOT NULL, last_heartbeat_at TIMESTAMPTZ NOT NULL); INSERT INTO public.$reconcile_probe VALUES (9002, 'PREPARING', CURRENT_TIMESTAMP - INTERVAL '10 minutes')"
reconcile_lock="((1146441807::bigint << 32) | (9002::bigint & 4294967295))"
reconcile_app="ci-quarantine-reconcile-worker"
reconcile_log="$(mktemp)"
( exec env PGAPPNAME="$reconcile_app" psql --host "${PGHOST:-localhost}" --username "${PGUSER:-duno}" --dbname "${PGDATABASE:-duno_migration_test}" --no-psqlrc --set ON_ERROR_STOP=1 --command "SELECT pg_advisory_lock($reconcile_lock); SELECT pg_sleep(120)" ) >"$reconcile_log" 2>&1 &
reconcile_pid=$!
reconcile_backend=""
for _ in $(seq 1 100); do
  reconcile_backend=$("${PSQL[@]}" --command "SELECT pid FROM pg_stat_activity WHERE application_name='$reconcile_app' AND state='active' AND query LIKE '%pg_sleep(120)%' LIMIT 1")
  [ -n "$reconcile_backend" ] && break
  if ! kill -0 "$reconcile_pid" 2>/dev/null; then cat "$reconcile_log"; echo "Reconciliation worker exited before acquiring advisory lock" >&2; exit 1; fi
  sleep 0.1
done
test -n "$reconcile_backend"
active_lock=$("${PSQL[@]}" --command "SELECT pg_try_advisory_lock($reconcile_lock)")
test "$active_lock" = "f"
active_status=$("${PSQL[@]}" --command "SELECT status FROM public.$reconcile_probe WHERE execution_id=9002")
test "$active_status" = "PREPARING"
echo "Reconciliation guard: live worker lock prevents stale PREPARING recovery"
terminated=$("${PSQL[@]}" --command "SELECT pg_terminate_backend($reconcile_backend)")
echo "Reconciliation backend termination result: $terminated"
test "$terminated" = "t"
wait "$reconcile_pid" 2>/dev/null || true
reconcile_pid=""
rm -f "$reconcile_log"
recovered=$("${PSQL[@]}" --command "SELECT pg_try_advisory_lock($reconcile_lock); UPDATE public.$reconcile_probe SET status='FAILED', last_heartbeat_at=CURRENT_TIMESTAMP WHERE execution_id=9002 AND status='PREPARING' AND last_heartbeat_at < CURRENT_TIMESTAMP - INTERVAL '5 minutes' RETURNING status; SELECT pg_advisory_unlock($reconcile_lock)")
echo "Reconciliation conditional transition output: [$recovered]"
test "$(printf '%s,' "$recovered" | tr '\n' ',')" = "t,FAILED,t,"
echo "Reconciliation recovery: abandoned worker lock acquired and stale PREPARING row conditionally marked FAILED"

echo "PostgreSQL backend-crash rollback and advisory-lock release passed."
