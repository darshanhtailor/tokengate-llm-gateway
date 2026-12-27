-- Reserve both RPM (+1) and TPM (+estimatedTokens) atomically for a tenant minute window.
-- KEYS[1]: tg:{tenantId}:rpm:{epochMinute}
-- KEYS[2]: tg:{tenantId}:tpm:{epochMinute}
-- ARGV[1]: rpmLimit
-- ARGV[2]: tpmLimit
-- ARGV[3]: estimatedTokens
-- ARGV[4]: ttlSeconds

local rpmKey = KEYS[1]
local tpmKey = KEYS[2]
local rpmLimit = tonumber(ARGV[1])
local tpmLimit = tonumber(ARGV[2])
local estimatedTokens = tonumber(ARGV[3])
local ttlSeconds = tonumber(ARGV[4])

local rawRpm = redis.call('GET', rpmKey)
local rawTpm = redis.call('GET', tpmKey)
local currentRpm = tonumber(rawRpm) or 0
local currentTpm = tonumber(rawTpm) or 0

if currentRpm + 1 > rpmLimit then
    local now = redis.call('TIME')
    local retryAfter = 60 - (tonumber(now[1]) % 60)
    return {0, 'RPM', retryAfter}
end

if currentTpm + estimatedTokens > tpmLimit then
    local now = redis.call('TIME')
    local retryAfter = 60 - (tonumber(now[1]) % 60)
    return {0, 'TPM', retryAfter}
end

redis.call('INCR', rpmKey)
if rawRpm == false then
    redis.call('EXPIRE', rpmKey, ttlSeconds)
end

if estimatedTokens > 0 then
    redis.call('INCRBY', tpmKey, estimatedTokens)
    if rawTpm == false then
        redis.call('EXPIRE', tpmKey, ttlSeconds)
    end
end

return {1, 'OK', 0}
