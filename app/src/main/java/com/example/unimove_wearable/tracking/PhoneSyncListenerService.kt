package com.example.unimove_wearable.tracking

import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONObject

private const val TAG = "WatchSyncDebug"

class PhoneSyncListenerService : WearableListenerService() {

    override fun onMessageReceived(messageEvent: MessageEvent) {
        FitnessTracker.initialize(applicationContext)
        Log.d(TAG, "Received phone message on ${messageEvent.path} from ${messageEvent.sourceNodeId}")

        when (messageEvent.path) {
            DataLayerContracts.PHONE_ACK_PATH -> handleAckMessage(messageEvent)
            DataLayerContracts.PHONE_COMMAND_PATH -> handleCommandMessage(messageEvent)
            else -> super.onMessageReceived(messageEvent)
        }
    }

    private fun handleAckMessage(messageEvent: MessageEvent) {
        runCatching {
            val payload = JSONObject(String(messageEvent.data, Charsets.UTF_8))
            FitnessTracker.handlePhoneAck(
                sessionId = payload.getLong(DataLayerContracts.KEY_SESSION_ID),
                sequenceNumber = payload.getLong(DataLayerContracts.KEY_SEQUENCE_NUMBER),
                accepted = payload.optBoolean(DataLayerContracts.KEY_ACCEPTED, true),
            )
        }.onFailure { error ->
            Log.e(TAG, "Failed to parse phone ack message", error)
        }
    }

    private fun handleCommandMessage(messageEvent: MessageEvent) {
        runCatching {
            val payload = JSONObject(String(messageEvent.data, Charsets.UTF_8))
            val command = payload.getString(DataLayerContracts.KEY_COMMAND)
            val sessionId = payload.takeIf { it.has(DataLayerContracts.KEY_SESSION_ID) }
                ?.getLong(DataLayerContracts.KEY_SESSION_ID)
            Log.i(TAG, "Applying phone command $command")

            when (command) {
                "START" -> {
                    val intent = Intent(this, TrackingForegroundService::class.java).apply {
                        action = TrackingForegroundService.ACTION_START
                    }
                    ContextCompat.startForegroundService(this, intent)
                }
                "STOP" -> {
                    val intent = Intent(this, TrackingForegroundService::class.java).apply {
                        action = TrackingForegroundService.ACTION_STOP
                    }
                    startService(intent)
                }
                else -> FitnessTracker.handlePhoneCommand(command, sessionId)
            }
        }.onFailure { error ->
            Log.e(TAG, "Failed to parse phone command message", error)
        }
    }
}
