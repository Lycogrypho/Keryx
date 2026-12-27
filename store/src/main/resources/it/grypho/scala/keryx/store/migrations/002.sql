-- 002: replies (DesignNotes.md DN6, F_0023).
-- A message may answer another one. A sent attempt keeps the channel's own message ID in 'detail'.
-- A native reply is looked up by it.

ALTER TABLE message ADD COLUMN in_reply_to TEXT;

CREATE INDEX attempt_reference ON attempt(channel, detail);
