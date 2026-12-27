-- 001: the initial schema (DesignNotes.md DN12, F_0007).
-- A message is stored once; each recipient has its own delivery; a mailbox item is a delivery
-- in state 'stored'. Bodies are opaque bytes, kept apart from the routing columns (DN9).

CREATE TABLE message (
  id            TEXT PRIMARY KEY,
  created       INTEGER NOT NULL,
  sender        TEXT NOT NULL,
  origin        TEXT NOT NULL,
  recipient     TEXT NOT NULL,
  via           TEXT,
  kind          TEXT NOT NULL,
  body          BLOB NOT NULL,
  signature_key TEXT,
  signature     TEXT
);

CREATE TABLE delivery (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  message_id   TEXT NOT NULL REFERENCES message(id),
  recipient    TEXT NOT NULL,
  state        TEXT NOT NULL,
  channel      TEXT,
  attempt      INTEGER,
  next_attempt INTEGER,
  reason       TEXT,
  deadline     INTEGER,
  acknowledged INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX delivery_mailbox ON delivery(recipient, state, acknowledged);

CREATE INDEX delivery_state ON delivery(state, next_attempt);

CREATE TABLE attempt (
  delivery_id    INTEGER NOT NULL REFERENCES delivery(id),
  channel        TEXT NOT NULL,
  number         INTEGER NOT NULL,
  at             INTEGER NOT NULL,
  outcome        TEXT NOT NULL,
  detail         TEXT,
  retry_after_ms INTEGER
);

CREATE INDEX attempt_delivery ON attempt(delivery_id);
