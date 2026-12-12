-- Token bucket, one atomic step. Redis runs a script to the end before it serves anyone else,
-- so "read tokens, refill, subtract" can never interleave between two requests (a GET + SET
-- from Java could: two requests read the same count and both pass).
--
-- KEYS[1]  bucket key
-- ARGV[1]  capacity (burst size)
-- ARGV[2]  refill rate, tokens per second (> 0)
-- ARGV[3]  cost of this request (1)
-- Returns { allowed (1/0), tokens left (floored), retry-after ms, ms until the bucket is full }
local capacity = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])
local cost = tonumber(ARGV[3])

-- The time comes from Redis itself, so several app servers with slightly different clocks agree.
local t = redis.call('TIME')
local now = t[1] * 1000 + math.floor(t[2] / 1000)

local state = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(state[1])
local ts = tonumber(state[2])
if tokens == nil then
  tokens = capacity
  ts = now
end

-- Refill for the time that passed, never above capacity.
local elapsed = math.max(0, now - ts)
tokens = math.min(capacity, tokens + elapsed * rate / 1000)

local allowed = 0
local retry = 0
if tokens >= cost then
  tokens = tokens - cost
  allowed = 1
else
  retry = math.ceil((cost - tokens) / rate * 1000)
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
-- An idle bucket would be full again after capacity/rate seconds; after that it carries no
-- information, so let Redis forget it (otherwise every client ever seen stays in memory).
local fullIn = math.ceil((capacity - tokens) / rate * 1000)
redis.call('PEXPIRE', KEYS[1], fullIn + 1000)

return { allowed, math.floor(tokens), retry, fullIn }
