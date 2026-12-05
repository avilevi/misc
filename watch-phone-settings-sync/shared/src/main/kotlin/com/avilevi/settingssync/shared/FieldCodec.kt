package com.avilevi.settingssync.shared

import com.google.android.gms.wearable.DataMap

/** FieldState <-> DataItem bytes. The same encoding in both directions. */
object FieldCodec {
    private const val K_VALUE = "value"
    private const val K_TS = "ts"
    private const val K_ORIGIN = "origin"
    private const val K_CAUSE = "cause"

    fun encode(state: FieldState): ByteArray {
        val map = DataMap()
        map.putBoolean(K_VALUE, state.value)
        map.putLong(K_TS, state.ts)
        map.putString(K_ORIGIN, state.origin)
        map.putString(K_CAUSE, state.cause.name)
        return map.toByteArray()
    }

    fun decode(bytes: ByteArray?): FieldState? {
        if (bytes == null || bytes.isEmpty()) return null
        return runCatching {
            val map = DataMap.fromByteArray(bytes) ?: return null
            FieldState(
                value = map.getBoolean(K_VALUE),
                ts = map.getLong(K_TS),
                origin = map.getString(K_ORIGIN) ?: "unknown",
                cause = runCatching { Cause.valueOf(map.getString(K_CAUSE) ?: Cause.USER.name) }
                    .getOrDefault(Cause.USER),
            )
        }.getOrNull()
    }

    private const val K_SLEEP_WRITABLE = "sleep_writable"

    fun encodeCaps(sleepWritable: Boolean): ByteArray {
        val map = DataMap()
        map.putBoolean(K_SLEEP_WRITABLE, sleepWritable)
        return map.toByteArray()
    }

    fun decodeCaps(bytes: ByteArray?): Boolean? {
        if (bytes == null || bytes.isEmpty()) return null
        return runCatching {
            DataMap.fromByteArray(bytes)?.getBoolean(K_SLEEP_WRITABLE, false)
        }.getOrNull()
    }
}
