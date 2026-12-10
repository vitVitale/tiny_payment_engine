-- One database and one login role per service; each role owns only its database
-- (specs/00-engineering-baseline.md §9, §13). Run once by the postgres image on an empty data volume.
-- The passwords are for the local compose stack only (00 §12.2).

CREATE ROLE api LOGIN PASSWORD 'api-local';
CREATE DATABASE api OWNER api;
REVOKE ALL ON DATABASE api FROM PUBLIC;

CREATE ROLE payments LOGIN PASSWORD 'payments-local';
CREATE DATABASE payments OWNER payments;
REVOKE ALL ON DATABASE payments FROM PUBLIC;

CREATE ROLE ledger LOGIN PASSWORD 'ledger-local';
CREATE DATABASE ledger OWNER ledger;
REVOKE ALL ON DATABASE ledger FROM PUBLIC;

CREATE ROLE vop LOGIN PASSWORD 'vop-local';
CREATE DATABASE vop OWNER vop;
REVOKE ALL ON DATABASE vop FROM PUBLIC;

CREATE ROLE risk LOGIN PASSWORD 'risk-local';
CREATE DATABASE risk OWNER risk;
REVOKE ALL ON DATABASE risk FROM PUBLIC;

CREATE ROLE csm LOGIN PASSWORD 'csm-local';
CREATE DATABASE csm OWNER csm;
REVOKE ALL ON DATABASE csm FROM PUBLIC;

CREATE ROLE notification LOGIN PASSWORD 'notification-local';
CREATE DATABASE notification OWNER notification;
REVOKE ALL ON DATABASE notification FROM PUBLIC;

-- the default databases are not for services either
REVOKE ALL ON DATABASE postgres FROM PUBLIC;
REVOKE ALL ON DATABASE template1 FROM PUBLIC;

-- tools/invariant-checker reads payments, ledger and csm through this role, never a service's own
-- (specs/26-observability.md §12): it can read their tables, now and as each service's migrations create them, and
-- write nothing. In production the role is the deployment's, on the standbys.
CREATE ROLE invariant_checker LOGIN PASSWORD 'invariant_checker-local';
ALTER ROLE invariant_checker SET default_transaction_read_only = on;
GRANT CONNECT ON DATABASE payments, ledger, csm TO invariant_checker;

\connect payments
GRANT USAGE ON SCHEMA public TO invariant_checker;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO invariant_checker;
ALTER DEFAULT PRIVILEGES FOR ROLE payments IN SCHEMA public GRANT SELECT ON TABLES TO invariant_checker;

\connect ledger
GRANT USAGE ON SCHEMA public TO invariant_checker;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO invariant_checker;
ALTER DEFAULT PRIVILEGES FOR ROLE ledger IN SCHEMA public GRANT SELECT ON TABLES TO invariant_checker;

\connect csm
GRANT USAGE ON SCHEMA public TO invariant_checker;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO invariant_checker;
ALTER DEFAULT PRIVILEGES FOR ROLE csm IN SCHEMA public GRANT SELECT ON TABLES TO invariant_checker;
