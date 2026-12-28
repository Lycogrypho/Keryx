-- 004: groups (DesignNotes.md DN5, F_0037).
-- A message to a group has a delivery per member. Its deliveries are looked up by message.

CREATE INDEX delivery_message ON delivery(message_id);
