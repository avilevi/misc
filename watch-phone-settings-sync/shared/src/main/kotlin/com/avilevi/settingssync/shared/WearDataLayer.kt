package com.avilevi.settingssync.shared

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable

/**
 * The transport. A DataItem per setting is both the wire message and the durable copy:
 * an item put while the other side is unreachable is delivered when it next connects,
 * and a freshly installed app reads the items that already exist.
 */
class WearDataLayer(context: Context) : StateTransport {
    private val app = context.applicationContext
    private val dataClient = Wearable.getDataClient(app)
    private val capabilityClient = Wearable.getCapabilityClient(app)

    // addListener's three-argument form takes a capability URI: wear://*<capability>.
    private val capabilityUri: Uri = Uri.Builder()
        .scheme("wear")
        .authority("*")
        .appendPath(SyncPaths.CAPABILITY)
        .build()

    override fun push(key: SettingKey, state: FieldState) {
        Log.i(TAG, "push ${key.path} value=${state.value} cause=${state.cause} ts=${state.ts} origin=${state.origin}")
        runCatching {
            dataClient.putDataItem(PutDataRequest.create(key.path).setData(FieldCodec.encode(state)))
                .addOnFailureListener { Log.w(TAG, "push ${key.path} failed: ${it.message}") }
        }.onFailure { Log.w(TAG, "push ${key.path} threw: ${it.message}") }
    }

    /** The watch's answer to "can this device actually write Bedtime Mode?". */
    fun pushCaps(sleepWritable: Boolean) {
        Log.i(TAG, "push caps sleep_writable=$sleepWritable")
        runCatching {
            dataClient.putDataItem(
                PutDataRequest.create(SyncPaths.CAPS).setData(FieldCodec.encodeCaps(sleepWritable)),
            ).addOnFailureListener { Log.w(TAG, "push caps failed: ${it.message}") }
        }.onFailure { Log.w(TAG, "push caps threw: ${it.message}") }
    }

    /** Everything currently known, including items that arrived while we were away. */
    fun pull(onField: (SettingKey, FieldState) -> Unit, onCaps: (Boolean) -> Unit) {
        runCatching {
            dataClient.dataItems.addOnSuccessListener { buffer ->
                try {
                    for (item in buffer) {
                        when (item.uri.path) {
                            SyncPaths.DND -> FieldCodec.decode(item.data)?.let {
                                Log.i(TAG, "pull dnd value=${it.value} cause=${it.cause} ts=${it.ts}")
                                onField(SettingKey.DND, it)
                            }
                            SyncPaths.SLEEP -> FieldCodec.decode(item.data)?.let {
                                Log.i(TAG, "pull sleep value=${it.value} cause=${it.cause} ts=${it.ts}")
                                onField(SettingKey.SLEEP, it)
                            }
                            SyncPaths.CAPS -> FieldCodec.decodeCaps(item.data)?.let {
                                Log.i(TAG, "pull caps sleep_writable=$it")
                                onCaps(it)
                            }
                        }
                    }
                } finally {
                    buffer.release()
                }
            }.addOnFailureListener { Log.w(TAG, "pull failed: ${it.message}") }
        }.onFailure { Log.w(TAG, "pull threw: ${it.message}") }
    }

    /**
     * "Connected" means a reachable node advertises the shared capability. Same
     * applicationId on both apps is what makes each one visible to the other.
     */
    fun observeConnectivity(onChange: (Boolean) -> Unit) {
        runCatching {
            val listener = CapabilityClient.OnCapabilityChangedListener { info ->
                onChange(info.nodes.isNotEmpty())
            }
            capabilityClient.addListener(
                listener, capabilityUri, CapabilityClient.FILTER_REACHABLE,
            )
            capabilityClient.getCapability(SyncPaths.CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                .addOnSuccessListener { onChange(it.nodes.isNotEmpty()) }
                .addOnFailureListener { onChange(false) }
        }.onFailure { Log.w(TAG, "connectivity observer failed: ${it.message}") }
    }

    private companion object {
        const val TAG = "SettingsSyncDataLayer"
    }
}
