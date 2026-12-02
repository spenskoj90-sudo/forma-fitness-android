package ru.forma.app

import androidx.room.withTransaction

internal data class BoundCloudChanges(
    val bundle: RemoteProfileBundle,
    val cursors: List<SyncPullRow>,
    val hasMore: Boolean,
)

internal interface AuthenticatedProfileChanges {
    suspend fun readForReview(lease: VerifiedSyncLease, key: SyncReviewRow): SyncRemoteEcho?
    suspend fun readChanges(
        lease: VerifiedSyncLease, id: String, measurement: SyncPullRow?, workout: SyncPullRow?,
    ): BoundCloudChanges?
}

internal class CloudRemoteChanged : IllegalStateException()

/** Poll only profiles already present and consented to in this account's Room workspace. */
internal class CloudInboundReconciler(
    private val database: FormaDatabase,
    private val identity: VerifiedSyncIdentity,
    private val remote: AuthenticatedProfileChanges,
    private val restorer: CloudProfileRestorer,
) {
    suspend fun run(): DeliveryBatchResult {
        val lease = identity.currentLease() ?: return DeliveryBatchResult.COMPLETE
        val review = database.syncReview()
        val profiles = database.sync().existingProfileIds(lease.uid)
        val waiting = database.sync().waitingParentProfileIds(lease.uid)
        val last = review.cursor(lease.uid, "", "rotation")?.recordId
        fun rotate(items:List<String>):List<String> {
            val start=items.indexOfFirst{last==null||it>last}.coerceAtLeast(0)
            return items.drop(start)+items.take(start)
        }
        val batch=(rotate(waiting)+rotate(profiles.filterNot(waiting::contains))).distinct().take(4)
        var hasMore = waiting.size > batch.count(waiting::contains)
        var blocked = false
        for (id in batch) {
            if (identity.currentLease() != lease) return DeliveryBatchResult.COMPLETE
            try {
                val changes = remote.readChanges(
                    lease, id, review.cursor(lease.uid, id, "measurement"), review.cursor(lease.uid, id, "workout"),
                )
                if (changes != null) {
                    val result = restorer.applyChanges(lease, id, changes)
                    // A conflicted parent leaves its child cursor parked.
                    hasMore = hasMore || (result.changesApplied && changes.hasMore)
                } else if (id in waiting) {
                    database.withTransaction {
                        if (identity.currentLease() != lease) throw LocalWorkoutAccessRevoked()
                        database.sync().blockWaitingChildren(lease.uid,id)
                        review.mark(SyncReviewRow(lease.uid,id,"profile",id))
                    }
                }
            } catch (revoked: LocalWorkoutAccessRevoked) {
                throw revoked
            } catch (_: CloudRemoteChanged) {
                hasMore = true
            } catch (_: IllegalArgumentException) {
                blocked = true
            } catch (_: IllegalStateException) {
                blocked = true
            }
            database.withTransaction {
                if (identity.currentLease() != lease) throw LocalWorkoutAccessRevoked()
                review.saveCursor(SyncPullRow(lease.uid, "", "rotation", 0, 0, id))
                if (identity.currentLease() != lease) throw LocalWorkoutAccessRevoked()
            }
        }
        return when {
            hasMore -> DeliveryBatchResult.RETRY
            blocked -> DeliveryBatchResult.BLOCKED
            else -> DeliveryBatchResult.COMPLETE
        }
    }
}
