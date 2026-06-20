# UniMove Phone Integration

This watch app is not automatically connected to the UniMove phone app yet.

What already exists in this repository:

- The watch collects distance, steps, heart rate, and elapsed time with Health Services.
- The watch publishes updates over the Wear OS Data Layer API every 5 seconds.

What still needs to exist in the UniMove phone app:

- A `WearableListenerService` to receive watch updates.
- A repository that saves the latest session state locally.
- A sync layer that writes the final session summary to Firebase.
- A UI screen or section that shows live watch stats and saved sessions.

## Data contract from the watch

The watch sends a `DataItem` on this path:

- `/unimove/fitness_data`

Keys:

- `sessionId: Long`
- `timestamp: Long`
- `elapsedMs: Long`
- `distanceMeters: Double`
- `steps: Long`
- `heartRate: Int`
- `isEnded: Boolean`

## Important behavior

- If the watch is not connected to the phone, Wear OS buffers `DataItem` updates and syncs them when the connection returns.
- `DataClient` is sync transport, not your database. The phone app must save a local copy and then upload to Firebase.
- Because the current watch app updates the same path repeatedly, the phone is guaranteed to get the latest state and end-of-session state. If you later want heart-rate charts or per-sample history, add a samples queue or unique per-sample paths.

## Phone app Gradle dependencies

```kotlin
implementation("com.google.android.gms:play-services-wearable:19.0.0")
implementation(platform("com.google.firebase:firebase-bom:34.4.0"))
implementation("com.google.firebase:firebase-firestore-ktx")
implementation("com.google.firebase:firebase-auth-ktx")
```

## Phone manifest

```xml
<service
    android:name=".wear.WatchDataListenerService"
    android:exported="true">
    <intent-filter>
        <action android:name="com.google.android.gms.wearable.BIND_LISTENER" />
    </intent-filter>
</service>
```

## Recommended phone-side models

```kotlin
data class WatchSessionUpdate(
    val sessionId: Long,
    val timestamp: Long,
    val elapsedMs: Long,
    val distanceMeters: Double,
    val steps: Long,
    val heartRate: Int,
    val isEnded: Boolean,
)

data class WorkoutSession(
    val id: String = "",
    val userId: String = "",
    val source: String = "watch",
    val startedAt: Long = 0L,
    val endedAt: Long = 0L,
    val durationMs: Long = 0L,
    val distanceMeters: Double = 0.0,
    val steps: Long = 0L,
    val avgHeartRate: Int? = null,
    val maxHeartRate: Int? = null,
)
```

## Phone receiver service

```kotlin
package com.yourapp.unimove.wear

import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.WearableListenerService

class WatchDataListenerService : WearableListenerService() {
    override fun onDataChanged(dataEvents: DataEventBuffer) {
        dataEvents.forEach { event ->
            if (event.type != DataEvent.TYPE_CHANGED) return@forEach

            val item = event.dataItem
            if (item.uri.path != "/unimove/fitness_data") return@forEach

            val map = DataMapItem.fromDataItem(item).dataMap
            val update = WatchSessionUpdate(
                sessionId = map.getLong("sessionId"),
                timestamp = map.getLong("timestamp"),
                elapsedMs = map.getLong("elapsedMs"),
                distanceMeters = map.getDouble("distanceMeters"),
                steps = map.getLong("steps"),
                heartRate = map.getInt("heartRate"),
                isEnded = map.getBoolean("isEnded"),
            )

            WatchSessionRepository(applicationContext).onWatchUpdate(update)
        }
    }
}
```

## Phone repository flow

Use this sequence:

1. Receive `WatchSessionUpdate`.
2. Save or update the current session in local storage.
3. Expose the current session to the UI with `Flow` or `StateFlow`.
4. When `isEnded == true`, convert the session to your final Firebase document and upload it.
5. Mark the local record as synced.

Skeleton:

```kotlin
class WatchSessionRepository(
    private val context: Context,
    private val firestore: FirebaseFirestore = Firebase.firestore,
    private val auth: FirebaseAuth = Firebase.auth,
) {
    suspend fun onWatchUpdate(update: WatchSessionUpdate) {
        saveLatestLocally(update)

        if (update.isEnded) {
            uploadFinalSession(update)
        }
    }

    private suspend fun saveLatestLocally(update: WatchSessionUpdate) {
        // Save into Room or DataStore-backed cache
    }

    private suspend fun uploadFinalSession(update: WatchSessionUpdate) {
        val uid = auth.currentUser?.uid ?: return
        val payload = mapOf(
            "userId" to uid,
            "source" to "watch",
            "sessionId" to update.sessionId,
            "endedAt" to update.timestamp,
            "durationMs" to update.elapsedMs,
            "distanceMeters" to update.distanceMeters,
            "steps" to update.steps,
            "heartRate" to update.heartRate,
        )

        firestore
            .collection("users")
            .document(uid)
            .collection("sessions")
            .document(update.sessionId.toString())
            .set(payload)
            .await()
    }
}
```

## What UI you need in UniMove

You do not need a separate page just for heart rate or steps unless your product wants deep analytics.

Recommended structure:

- Reuse your existing workout/session page if UniMove already has one.
- Add a `Watch Workout` or `Live Session` section that shows:
  - elapsed time
  - distance
  - steps
  - current heart rate
  - watch connection/sync status
- Add a `Session Detail` page for finished workouts.
- Put advanced metrics like average heart rate, peak heart rate, and pace on the detail page, not separate pages.

If UniMove has no workout UI at all, create only these two screens first:

- `LiveWatchSessionScreen`
- `WorkoutSessionDetailScreen`

## Offline and reconnect behavior

Desired product behavior:

- User can start the watch app without the phone connected.
- Watch tracks locally on-device.
- Watch sends Data Layer updates whenever a connection exists.
- When the phone reconnects, the latest buffered session update arrives.
- The phone stores it locally first.
- If the update marks the workout ended, the phone uploads the final session to Firebase.

If you want stronger reliability than "latest state only", add one of these:

- Room on the watch to store full sessions before sync.
- A phone ack mechanism using MessageClient.
- A final `/unimove/session_summary/{sessionId}` data item so completed sessions are clearly separated from live updates.

## Best next step

Integrate the phone app in this order:

1. Add `WatchDataListenerService`.
2. Save updates locally in Room.
3. Show a live session card in the existing UniMove workout/home UI.
4. Upload final ended sessions to Firestore.
5. Add detailed charts only after end-to-end sync works.
