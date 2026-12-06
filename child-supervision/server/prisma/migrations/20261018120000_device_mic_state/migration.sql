-- Live microphone state, reported by the child in `hello` and `state`.
-- free | in_call | in_use. Separate from micReady, which is the FGS type.
ALTER TABLE "Device" ADD COLUMN "micState" TEXT;

-- Whether the child has the call-capture accessibility service enabled and
-- connected. A capability, not a guarantee that Android will deliver audio.
ALTER TABLE "Device" ADD COLUMN "callCapture" BOOLEAN NOT NULL DEFAULT false;
