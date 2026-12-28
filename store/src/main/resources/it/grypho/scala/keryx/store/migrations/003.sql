-- 003: long messages (DesignNotes.md DN7, F_0024).
-- A message beyond a channel's limit goes out in parts. Each attempt says which part it sent.

ALTER TABLE attempt ADD COLUMN part INTEGER NOT NULL DEFAULT 1;
