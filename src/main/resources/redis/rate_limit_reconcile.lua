-- Reconcile TPM usage after upstream completion by applying (actualTokens - estimatedTokens).
-- Floors at 0 and never deletes an existing TTL.
-- KEYS[1]: tg:{tenantId}:tpm:{epochMinute}
-- ARGV[1]: delta (actualTokens - estimatedTokens)
-- ARGV[2]: ttlSeconds (used only when the key does not exist yet and delta > 0)

local tpmKey = KEYS[1]
local delta = tonumber(ARGV[1])
local ttlSeconds = tonumber(ARGV[2])

local rawTpm = redis.call('GET', tpmKey)
if rawTpm == false then
    if delta > 0 then
        redis.call('SET', tpmKey, delta, 'EX', ttlSeconds)
        return delta
    end
    return 0
end

local currentTpm = tonumber(rawTpm) or 0
local targetTpm = currentTpm + delta
if targetTpm < 0 then
    targetTpm = 0
end

if targetTpm ~= currentTpm then
    redis.call('SET', tpmKey, targetTpm, 'KEEPTTL')
end

return targetTpm
