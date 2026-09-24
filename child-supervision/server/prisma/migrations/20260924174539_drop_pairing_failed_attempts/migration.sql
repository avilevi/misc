-- The per-code attempt counter was never reachable: a wrong guess names a code that
-- does not exist, so `noteFailedAttempt` had no row to increment and the lockout could
-- never trigger. It looked like a security control without being one, which is worse
-- than having none at all.
--
-- Guessing is throttled by a rate limiter on the redeem route instead, where it can
-- actually apply. The codes themselves are 40 bits with a 15-minute life, so guessing
-- was never the realistic threat anyway — a leaked code is.

ALTER TABLE "PairingCode" DROP COLUMN "failedAttempts";
