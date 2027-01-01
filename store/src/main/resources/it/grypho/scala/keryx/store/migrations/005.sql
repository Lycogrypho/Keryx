-- 005: a mailbox per channel (DesignNotes.md DN12, F_0038).
-- A stored delivery names the pull channel whose mailbox holds it. Until now MCP was the only one.

UPDATE delivery SET channel = 'mcp' WHERE state = 'stored' AND channel IS NULL;
