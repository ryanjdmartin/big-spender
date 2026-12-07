package com.publabs.bigspender.sync

import com.google.firebase.Timestamp
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.JsonObject

/**
 * [RemoteStore] on Cloud Firestore for one household and one signed-in user.
 *
 *   SHARED  name -> households/{hid}/{name}/{id}
 *   PRIVATE name -> households/{hid}/private/{uid}/{name}/{id}
 *
 * Every document it writes also gets two bookkeeping fields, which are stripped again on read:
 * `_serverTime` (Firestore server timestamp of the write; the pull cursor) and `_node` (the
 * writing install). All writes go through transactions, which need the network, so there are
 * never locally pending writes and a snapshot always shows server-confirmed documents.
 */
class FirestoreRemoteStore(
    private val db: FirebaseFirestore,
    private val householdId: String,
    private val uid: String,
    private val nodeId: String,
) : RemoteStore {

    private fun collection(c: RemoteCollection): CollectionReference {
        val household = db.collection(HOUSEHOLDS).document(householdId)
        return when (c.scope) {
            RemoteScope.SHARED -> household.collection(c.name)
            RemoteScope.PRIVATE -> household.collection(PRIVATE).document(uid).collection(c.name)
        }
    }

    private fun document(ref: DocRef): DocumentReference = collection(ref.collection).document(ref.id)

    override suspend fun <R> transact(block: (read: (DocRef) -> JsonObject?) -> TxResult<R>): R =
        db.runTransaction { tx ->
            val result = block { ref -> rowOf(tx.get(document(ref))) }
            for ((ref, doc) in result.writes) {
                if (doc == null) {
                    tx.delete(document(ref))
                } else {
                    val data = HashMap<String, Any?>(FirestoreValues.toMap(doc))
                    data[SERVER_TIME] = FieldValue.serverTimestamp()
                    data[NODE] = nodeId
                    tx.set(document(ref), data)
                }
            }
            Holder(result.value)
        }.await().value

    override fun listen(collection: RemoteCollection, after: Long?): Flow<List<RemoteDoc>> = callbackFlow {
        val registration = query(collection, after).addSnapshotListener(MetadataChanges.EXCLUDE) { snapshot, error ->
            if (error != null) {
                close(error)
            } else if (snapshot != null) {
                val docs = snapshot.documentChanges
                    .filter { it.type != DocumentChange.Type.REMOVED }
                    .mapNotNull { remoteDoc(it.document) }
                trySend(docs)
            }
        }
        awaitClose { registration.remove() }
    }.buffer(Channel.UNLIMITED)

    override suspend fun fetch(collection: RemoteCollection, after: Long?): List<RemoteDoc> =
        query(collection, after).get(Source.SERVER).await().documents.mapNotNull(::remoteDoc)

    private fun query(c: RemoteCollection, after: Long?): Query {
        val ordered = collection(c).orderBy(SERVER_TIME)
        // Re-read a short stretch before the cursor: applying a document twice is harmless, and it
        // covers writes whose server time is marginally older than one already seen.
        return if (after == null) ordered else ordered.whereGreaterThan(SERVER_TIME, timestamp(after - OVERLAP_MICROS))
    }

    private fun rowOf(snapshot: DocumentSnapshot): JsonObject? {
        val data = snapshot.data ?: return null
        return FirestoreValues.toJson(data.filterKeys { it != SERVER_TIME && it != NODE })
    }

    private fun remoteDoc(snapshot: DocumentSnapshot): RemoteDoc? {
        val row = rowOf(snapshot) ?: return null
        val time = snapshot.getTimestamp(SERVER_TIME, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE) ?: return null
        return RemoteDoc(snapshot.id, row, micros(time), snapshot.getString(NODE))
    }

    /** `runTransaction` cannot return null, and R may be nullable. */
    private class Holder<R>(val value: R)

    companion object {
        const val HOUSEHOLDS = "households"
        const val PRIVATE = "private"
        const val SERVER_TIME = "_serverTime"
        const val NODE = "_node"
        private const val OVERLAP_MICROS = 2_000_000L

        /** Firestore stores timestamps with microsecond precision, so this round-trips exactly. */
        fun micros(t: Timestamp): Long = t.seconds * 1_000_000L + t.nanoseconds / 1_000

        fun timestamp(micros: Long): Timestamp {
            val clamped = micros.coerceAtLeast(0)
            return Timestamp(clamped / 1_000_000L, ((clamped % 1_000_000L) * 1_000).toInt())
        }
    }
}
