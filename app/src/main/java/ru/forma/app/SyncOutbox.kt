package ru.forma.app

import androidx.room.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.Flow
import ru.forma.domain.*
import java.util.UUID

// Profile bindings are created by explicit consent for a verified Firebase UID.
@Entity(tableName="sync_bindings", indices=[Index(value=["accountUid"])])
data class SyncBindingRow(
 @PrimaryKey val profileId:String,
 val accountUid:String,
 val consentAtMs:Long
)
@Serializable
@Entity(tableName="sync_outbox", indices=[
 Index(value=["accountUid","profileId","kind","recordId","revision"],unique=true),
 Index(value=["state"])
])
data class SyncOutboxRow(
 @PrimaryKey val opId:String,
 val accountUid:String,
 val profileId:String,
 val kind:String,
 val recordId:String,
 val revision:Int,
 val snapshot:String,
 val state:String,
 val tombstone:Boolean,
 val createdAtMs:Long
)
/**
 * Aggregate counts have no account data or JSON snapshots. This does not
 * establish remote delivery and must be queried only under a verified lease.
 */
data class SyncOutboxCounts(
 val total:Int,val pending:Int,val conflicts:Int,val acknowledged:Int
)

@Dao interface SyncOutboxDao {
 @Query("SELECT MAX(rowid) FROM sync_outbox WHERE accountUid=:uid AND state='PENDING'")
 fun outboxInsertWatermark(uid:String):Flow<Long?>
 @Query("SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN state IN ('PENDING','WAITING_PARENT','BLOCKED_PARENT') THEN 1 ELSE 0 END), 0) AS pending, COALESCE(SUM(CASE WHEN state='CONFLICT' THEN 1 ELSE 0 END), 0) AS conflicts, COALESCE(SUM(CASE WHEN state='ACKED' THEN 1 ELSE 0 END), 0) AS acknowledged FROM sync_outbox WHERE accountUid=:uid")
 suspend fun countsForVerifiedAccount(uid:String):SyncOutboxCounts

 @Query("SELECT * FROM sync_bindings WHERE profileId=:profileId")
 suspend fun binding(profileId:String):SyncBindingRow?
 @Query("SELECT b.profileId FROM sync_bindings b INNER JOIN profiles p ON p.id=b.profileId WHERE b.accountUid=:uid AND b.consentAtMs>0 ORDER BY b.profileId")
 suspend fun existingProfileIds(uid:String):List<String>
 // The repository writes this together with the initial outbox snapshot.
 @Insert(onConflict=OnConflictStrategy.ABORT)
 suspend fun bindForVerifiedConsent(row:SyncBindingRow)
 // Diagnostics may count all records, but cannot read another account's payload.
 @Query("SELECT COUNT(*) FROM sync_outbox")
 suspend fun totalRows():Int
 // The eventual sender MUST use the verified Firebase Auth UID, not a UI/profile field.
 // Parent profile must exist before nested measurement/workout creates.
 // Its final tombstone goes last, as Firestore denies writes below a deleted parent.
 // Revisions for each document remain in ascending order; never skip older events.
 // Newer revisions of the *same* document may not skip an unresolved
 // conflict. A conflicting parent profile also blocks all its nested data:
 // uploading a child below a divergent remote parent could mix histories.
 // Other independent profiles remain eligible for progress.
 @Query("SELECT * FROM sync_outbox AS current WHERE current.state='PENDING' AND current.accountUid=:uid AND NOT EXISTS (SELECT 1 FROM sync_outbox AS older WHERE older.accountUid=current.accountUid AND older.profileId=current.profileId AND older.kind=current.kind AND older.recordId=current.recordId AND older.revision<current.revision AND older.state='CONFLICT') AND (current.kind='profile' OR (NOT EXISTS (SELECT 1 FROM sync_outbox AS blockedProfile WHERE blockedProfile.accountUid=current.accountUid AND blockedProfile.profileId=current.profileId AND blockedProfile.kind='profile' AND blockedProfile.state='CONFLICT') AND NOT EXISTS (SELECT 1 FROM sync_outbox AS parentGate WHERE parentGate.accountUid=current.accountUid AND parentGate.profileId=current.profileId AND parentGate.state IN ('WAITING_PARENT','BLOCKED_PARENT')))) ORDER BY current.profileId,CASE WHEN current.kind='profile' AND current.tombstone=0 THEN 0 WHEN current.kind='profile' THEN 2 ELSE 1 END,current.kind,current.recordId,current.revision")
 suspend fun pendingForAccount(uid:String):List<SyncOutboxRow>
 @Query("SELECT * FROM sync_outbox AS current WHERE current.state='PENDING' AND current.accountUid=:uid AND NOT EXISTS (SELECT 1 FROM sync_outbox AS older WHERE older.accountUid=current.accountUid AND older.profileId=current.profileId AND older.kind=current.kind AND older.recordId=current.recordId AND older.revision<current.revision AND older.state='CONFLICT') AND (current.kind='profile' OR (NOT EXISTS (SELECT 1 FROM sync_outbox AS blockedProfile WHERE blockedProfile.accountUid=current.accountUid AND blockedProfile.profileId=current.profileId AND blockedProfile.kind='profile' AND blockedProfile.state='CONFLICT') AND NOT EXISTS (SELECT 1 FROM sync_outbox AS parentGate WHERE parentGate.accountUid=current.accountUid AND parentGate.profileId=current.profileId AND parentGate.state IN ('WAITING_PARENT','BLOCKED_PARENT')))) ORDER BY current.profileId,CASE WHEN current.kind='profile' AND current.tombstone=0 THEN 0 WHEN current.kind='profile' THEN 2 ELSE 1 END,current.kind,current.recordId,current.revision LIMIT 1")
 suspend fun nextPendingForAccount(uid:String):SyncOutboxRow?
 @Query("UPDATE sync_outbox SET state='WAITING_PARENT' WHERE state='PENDING' AND accountUid=:uid AND opId=:opId AND profileId=:profileId AND kind=:kind AND recordId=:recordId AND revision=:revision AND snapshot=:snapshot AND tombstone=:tombstone")
 suspend fun deferExactForParent(
  uid:String,opId:String,profileId:String,kind:String,recordId:String,
  revision:Int,snapshot:String,tombstone:Boolean
 ):Int
 @Query("SELECT DISTINCT profileId FROM sync_outbox WHERE accountUid=:uid AND state='WAITING_PARENT' ORDER BY profileId")
 suspend fun waitingParentProfileIds(uid:String):List<String>
 @Query("UPDATE sync_outbox SET state='BLOCKED_PARENT' WHERE accountUid=:uid AND profileId=:profileId AND state='WAITING_PARENT'")
 suspend fun blockWaitingChildren(uid:String,profileId:String):Int
 @Query("UPDATE sync_outbox SET state='PENDING' WHERE accountUid=:uid AND profileId=:profileId AND state IN ('WAITING_PARENT','BLOCKED_PARENT')")
 suspend fun resumeParentBlockedChildren(uid:String,profileId:String):Int
 // ACK is permitted only AFTER the authenticated adapter has read back
 // an exact remote opId/revision/payload/tombstone for this verified UID.
 // This Room transition records the locally verified server echo.
 @Query("UPDATE sync_outbox SET state='ACKED' WHERE state='PENDING' AND accountUid=:uid AND opId=:opId AND profileId=:profileId AND kind=:kind AND recordId=:recordId AND revision=:revision AND snapshot=:snapshot AND tombstone=:tombstone")
 suspend fun acknowledgeExactRemoteEcho(
  uid:String,opId:String,profileId:String,kind:String,recordId:String,
  revision:Int,snapshot:String,tombstone:Boolean
 ):Int
 // Comparing remote predecessor prevents a newly connected device from
 // treating a different account/device revision as its own confirmed history.
 @Query("SELECT * FROM sync_outbox WHERE accountUid=:uid AND profileId=:profileId AND kind=:kind AND recordId=:recordId AND revision=:revision LIMIT 1")
 suspend fun revisionForAccount(uid:String,profileId:String,kind:String,recordId:String,revision:Int):SyncOutboxRow?
 @Query("SELECT * FROM sync_outbox WHERE accountUid=:uid AND profileId=:profileId AND kind=:kind AND recordId=:recordId ORDER BY revision DESC LIMIT 1")
 suspend fun headForAccount(uid:String,profileId:String,kind:String,recordId:String):SyncOutboxRow?
 @Query("SELECT * FROM sync_outbox WHERE accountUid=:uid AND profileId=:profile AND kind=:kind AND recordId=:record AND state!='ACKED' ORDER BY revision")
 suspend fun unresolvedRecord(uid:String,profile:String,kind:String,record:String):List<SyncOutboxRow>
 @Query("DELETE FROM sync_outbox WHERE accountUid=:uid AND profileId=:profile AND kind=:kind AND recordId=:record AND state!='ACKED'")
 suspend fun retireReviewedRecord(uid:String,profile:String,kind:String,record:String):Int
 @Query("SELECT * FROM sync_outbox WHERE accountUid=:uid AND profileId=:profile AND kind=:kind AND recordId=:record AND state='ACKED' ORDER BY revision DESC LIMIT 1")
 suspend fun latestReceipt(uid:String,profile:String,kind:String,record:String):SyncOutboxRow?
 // Conflicts preserve the exact local snapshot/opId and survive process death.
 // No remote conflicting payload is stored until reviewed by an authenticated
 // conflict UI. Resolving it archives the device snapshot and queued operations.
 @Query("UPDATE sync_outbox SET state='CONFLICT' WHERE state='PENDING' AND accountUid=:uid AND opId=:opId AND profileId=:profileId AND kind=:kind AND recordId=:recordId AND revision=:revision AND snapshot=:snapshot AND tombstone=:tombstone")
 suspend fun parkExactConflict(
  uid:String,opId:String,profileId:String,kind:String,recordId:String,
  revision:Int,snapshot:String,tombstone:Boolean
 ):Int
 @Query("SELECT * FROM sync_outbox WHERE state='CONFLICT' AND accountUid=:uid ORDER BY profileId,kind,recordId,revision")
 suspend fun conflictsForAccount(uid:String):List<SyncOutboxRow>
 // A child is eligible only after an exact parent-profile server ACK.
 @Query("SELECT * FROM sync_outbox WHERE accountUid=:uid AND profileId=:profileId AND kind='profile' AND state='ACKED' ORDER BY revision DESC LIMIT 1")
 suspend fun latestAcknowledgedProfileForAccount(uid:String,profileId:String):SyncOutboxRow?
 @Query("SELECT MAX(revision) FROM sync_outbox WHERE accountUid=:uid AND profileId=:profileId AND kind=:kind AND recordId=:recordId")
 suspend fun latestRevision(uid:String,profileId:String,kind:String,recordId:String):Int?
 @Insert(onConflict=OnConflictStrategy.ABORT)
 suspend fun enqueue(row:SyncOutboxRow)
}

@Serializable internal data class CloudProfilePayload(
 val name:String,val age:Int,val heightCm:Double,val weightKg:Double,
 val experience:String,val equipment:List<String>,val limitations:String,
 val primary:String,val secondary:String?,val priorities:List<String>,
 val days:List<Int>,val recovery:Int
)
@Serializable internal data class CloudMeasurementPayload(val dateMs:Long,val values:Map<String,Double>)
@Serializable internal data class CloudWorkoutPayload(
 val day:TrainingDay,val startedMs:Long,val finishedMs:Long,
 val sets:List<SetResult>,val status:String,val activeSeconds:Int,
 val painReported:Boolean
)
// Keep the local→cloud path contract identical to Firestore stableId().
// A legacy odd ID remains safe in Room; explicit binding fails atomically
// rather than silently rewriting historical UUIDs or losing queued data.
internal val cloudDocumentId=Regex("^[A-Za-z0-9_-]{1,128}$")
internal const val MAX_CLOUD_REVISION = Int.MAX_VALUE - 1
internal fun Profile.cloudPayload()=CloudProfilePayload(
 name,age,heightCm,weightKg,experience.name,
 equipment.map{it.name}.sorted(),limitations,primary.name,secondary?.name,
 priorities.map{it.name}.sorted(),days.sorted(),recovery
)
internal fun Measurement.cloudPayload()=CloudMeasurementPayload(dateMs,values.toSortedMap())
internal fun Workout.cloudPayload():CloudWorkoutPayload {
 require(status==Phase.DONE||status==Phase.STOPPED){"No unfinished workout uploads"}
 return CloudWorkoutPayload(day,startedMs,finishedMs,sets,status.name,activeSeconds,painReported)
}

/**
 * Called only inside an existing db.withTransaction profile mutation.
 * Offline mutations with no consent binding never queue or upload anything;
 * session ticks do not change profile/history/measurement projections.
 */
internal suspend fun enqueueBoundChanges(db:FormaDatabase,before:Profile?,after:Profile,json:Json){
 val binding=db.sync().binding(after.id)?:return
 require(binding.profileId==after.id&&binding.accountUid.isNotBlank()&&binding.consentAtMs>0){
  "Verified account consent is required"
 }
 require(cloudDocumentId.matches(after.id)){"Profile ID cannot be represented in Firestore"}
 suspend fun queue(kind:String,id:String,payload:String,tombstone:Boolean=false){
  require(cloudDocumentId.matches(id)){"Record ID cannot be represented in Firestore"}
  val last=db.sync().latestRevision(binding.accountUid,after.id,kind,id)?:0
  require(last<MAX_CLOUD_REVISION){"Sync revision exhausted"}
  db.sync().enqueue(SyncOutboxRow(
   opId=UUID.randomUUID().toString(),accountUid=binding.accountUid,
   profileId=after.id,kind=kind,recordId=id,revision=last+1,
   snapshot=payload,state="PENDING",tombstone=tombstone,
   createdAtMs=System.currentTimeMillis()
  ))
 }
 if(before?.cloudPayload()!=after.cloudPayload())
  queue("profile",after.id,json.encodeToString(after.cloudPayload()))

 val oldMeasures=before?.measurements.orEmpty().associateBy{it.id}
 val newMeasures=after.measurements.associateBy{it.id}
 require(newMeasures.size==after.measurements.size){"Duplicate measurement UUID"}
 after.measurements.forEach{m->
  if(oldMeasures[m.id]!=m)queue("measurement",m.id,json.encodeToString(m.cloudPayload()))
 }
 before?.measurements.orEmpty().forEach{m->
  if(m.id !in newMeasures)queue("measurement",m.id,json.encodeToString(m.cloudPayload()),true)
 }

 val oldWorkouts=before?.history.orEmpty().associateBy{it.id}
 val newWorkouts=after.history.associateBy{it.id}
 require(newWorkouts.size==after.history.size){"Duplicate workout UUID"}
 after.history.forEach{w->
  if(oldWorkouts[w.id]!=w)queue("workout",w.id,json.encodeToString(w.cloudPayload()))
 }
 before?.history.orEmpty().forEach{w->
  if(w.id !in newWorkouts)queue("workout",w.id,json.encodeToString(w.cloudPayload()),true)
 }
 // before.active/after.active, timers and in-progress sets remain local.
}
