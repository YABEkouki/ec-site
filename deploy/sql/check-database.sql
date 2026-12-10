-- Feature158-B: checks that the database can run the EC site, as the application user (not the master user).
-- psql -X -v ON_ERROR_STOP=1 -h <rds-endpoint> -U ecsite_app -d ecsite -f deploy/sql/check-database.sql
-- Every line must say "ok". An error means the application (or order editing) cannot run on this database.
\pset footer off
SELECT CASE WHEN current_setting('server_version_num')::int >= 170000 THEN 'ok' ELSE 'NG' END AS postgresql_17,
       current_setting('server_version') AS version;
SELECT CASE WHEN current_setting('track_commit_timestamp')='on' THEN 'ok' ELSE 'NG' END AS track_commit_timestamp,
       CASE WHEN current_setting('fsync')='on' THEN 'ok' ELSE 'NG' END AS fsync,
       CASE WHEN current_setting('synchronous_commit')='on' THEN 'ok' ELSE 'NG' END AS synchronous_commit;
-- Feature161: psql and other non-application sessions start in the database default time zone. The application
-- sets Asia/Tokyo itself; this keeps hand-run SQL (localtimestamp, now() into timestamp columns) in the same time.
SELECT CASE WHEN current_setting('TimeZone')='Asia/Tokyo' THEN 'ok' ELSE 'NG (timezone=Asia/Tokyo in the parameter group)' END AS default_time_zone,
       current_setting('TimeZone') AS time_zone;
SELECT CASE WHEN NOT rolsuper THEN 'ok' ELSE 'NG (use the application user)' END AS not_superuser, rolname
  FROM pg_roles WHERE rolname=current_user;
SELECT CASE WHEN (SELECT datdba FROM pg_database WHERE datname=current_database())
                 =(SELECT oid FROM pg_roles WHERE rolname=current_user) THEN 'ok' ELSE 'NG' END AS owns_database,
       CASE WHEN (SELECT nspowner FROM pg_namespace WHERE nspname='public')
                 =(SELECT oid FROM pg_roles WHERE rolname=current_user) THEN 'ok' ELSE 'NG' END AS owns_public_schema;
-- Order editing (Feature125 runtime, V71/V76) reads the cluster identity and boot time.
SELECT CASE WHEN s.system_identifier IS NOT NULL AND c.timeline_id IS NOT NULL THEN 'ok' ELSE 'NG' END AS pg_control,
       c.timeline_id AS timeline
  FROM pg_control_system() s CROSS JOIN pg_control_checkpoint() c;
SELECT CASE WHEN pg_postmaster_start_time() IS NOT NULL THEN 'ok' ELSE 'NG' END AS postmaster_start_time,
       CASE WHEN pg_current_xact_id() IS NOT NULL THEN 'ok' ELSE 'NG' END AS current_xact_id,
       CASE WHEN NOT pg_is_in_recovery() THEN 'ok' ELSE 'NG (not the primary)' END AS primary_server;
