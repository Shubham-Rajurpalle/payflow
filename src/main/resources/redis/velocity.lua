-- Count one event inside a window, atomically.
-- KEYS[1]  counter key
-- ARGV[1]  window length in milliseconds
-- Returns the count INCLUDING this event.
--
-- The window starts at the FIRST event and the key disappears when it ends (a "fixed window").
-- INCR and PEXPIRE in one script means a crash can never leave a counter that never expires.
-- Known limit: a burst split across the boundary of two windows is counted as two small bursts.
local count = redis.call('INCR', KEYS[1])
if count == 1 then
  redis.call('PEXPIRE', KEYS[1], ARGV[1])
end
return count
