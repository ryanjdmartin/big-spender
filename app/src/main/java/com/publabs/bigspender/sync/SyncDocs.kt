package com.publabs.bigspender.sync

import com.publabs.bigspender.domain.sync.FieldClocks
import com.publabs.bigspender.domain.sync.SyncMeta
import com.publabs.bigspender.domain.sync.mergeFields
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/*
 * Pure document logic of the sync engine: merging the wire form of a row with the remote document,
 * and deciding where a row lives (shared collection or its owner's private collection).
 *
 * SECRET GIFTS
 *
 * A transaction with `secretOwnerUid != null`, and every split of it, lives only in
 * households/{hid}/private/{ownerUid}/..., which the security rules open to that uid alone.
 *
 *  - Made secret after the partner already had it: in one server transaction the owner's phone
 *    writes the full row to the private collection and replaces the shared document with a STUB
 *    `{id, secretStub: true, secretOwnerUid, updatedAt}`. The stub carries no merchant, amount,
 *    date or clocks. The partner's phone sees the stub and physically deletes its local copy and
 *    the copy's splits (a tombstone would keep the details in its database).
 *  - Secret from the start: nothing is written to the shared collection at all.
 *  - Revealed (`secretOwnerUid` cleared by the owner): the full row is written over the stub in
 *    the shared collection and the private document is deleted; the partner's phone receives it
 *    as a new row.
 *  - A phone never uploads a row whose secret owner is someone else, and never writes over a stub
 *    that belongs to someone else (it drops its local copy instead). firestore.rules enforces the
 *    same on the server.
 *
 * A stub is never merged: it has no fields worth keeping, and its clocks must not outvote anything.
 *
 * WHAT WOULD GIVE A GIFT AWAY
 *
 * A learned merchant names the shop, and the `reason` of a link can quote the amount. While the
 * transactions behind such a row ([TELLTALE]) are secret it is kept like them: in the owner's
 * private collection, with a stub in place of a shared document there already was, on which the
 * partner's phone deletes its copy. The row itself does not say that it is hidden; the engine works
 * that out from the transactions, and shares it again after the reveal.
 */
object SyncDocs {
    const val TRANSACTIONS = "transactions"
    const val TRANSACTION_SPLITS = "transaction_splits"
    const val MERCHANT_MAPPINGS = "merchant_mappings"
    const val RECONCILIATION_LINKS = "reconciliation_links"

    const val SECRET_OWNER = "secretOwnerUid"
    const val SECRET_STUB = "secretStub"
    const val TRANSACTION_ID = "transactionId"

    /** Collections whose rows can be secret (directly, or through their parent transaction). */
    val SECRET_CAPABLE: Set<String> = setOf(TRANSACTIONS, TRANSACTION_SPLITS)

    /** Collections with rows that can give a secret transaction away. */
    val TELLTALE: Set<String> = setOf(MERCHANT_MAPPINGS, RECONCILIATION_LINKS)

    /** Whether a row of [TELLTALE] would give a secret gift of this user away. */
    enum class Telltale {
        NO,

        /**
         * A new merchant that no transaction in the open is from, while this user hides something:
         * it can be another name of the gift's shop, as an alert and the statement often differ.
         */
        MAYBE,
        YES,
    }

    private val STUB_KEYS = setOf(SyncMeta.ID, SECRET_STUB, SECRET_OWNER, SyncMeta.UPDATED_AT)

    fun string(doc: JsonObject, key: String): String? = (doc[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    fun secretOwner(doc: JsonObject): String? = string(doc, SECRET_OWNER)

    fun isStub(doc: JsonObject): Boolean = (doc[SECRET_STUB] as? JsonPrimitive)?.booleanOrNull == true

    /**
     * True for a shared-collection document that only says "this row is hidden". A full document
     * naming a secret owner should never be in a shared collection; if one is, it is treated like a
     * stub so it is neither merged nor kept.
     */
    fun hidesRow(sharedDoc: JsonObject): Boolean = isStub(sharedDoc) || secretOwner(sharedDoc) != null

    fun stub(id: String, ownerUid: String, updatedAt: Long): JsonObject = JsonObject(
        mapOf(
            SyncMeta.ID to JsonPrimitive(id),
            SECRET_STUB to JsonPrimitive(true),
            SECRET_OWNER to JsonPrimitive(ownerUid),
            SyncMeta.UPDATED_AT to JsonPrimitive(updatedAt),
        ),
    )

    private fun dataFields(doc: JsonObject) = doc.filterKeys { it !in SyncMeta.NON_DATA_FIELDS }

    private fun updatedAt(doc: JsonObject): Long = (doc[SyncMeta.UPDATED_AT] as? JsonPrimitive)?.longOrNull ?: 0L

    /**
     * Per-field merge of two wire-form documents of the same row. Fields either side does not know
     * (written by a newer app version) are carried along. With [remote] null the result is [local].
     * When no field has a clock on either side (identical seed rows from two phones) local wins and,
     * the seeds being equal, the result equals the remote document, so nothing needs writing.
     */
    fun mergeDocs(local: JsonObject, remote: JsonObject?): JsonObject {
        if (remote == null) return local
        val merge = mergeFields(
            dataFields(local),
            FieldClocks.parse(string(local, SyncMeta.FIELD_CLOCKS)),
            dataFields(remote),
            FieldClocks.parse(string(remote, SyncMeta.FIELD_CLOCKS)),
        )
        val id = local[SyncMeta.ID] ?: remote[SyncMeta.ID] ?: JsonPrimitive("")
        return JsonObject(
            merge.fields + mapOf(
                SyncMeta.ID to id,
                SyncMeta.UPDATED_AT to JsonPrimitive(maxOf(updatedAt(local), updatedAt(remote))),
                SyncMeta.FIELD_CLOCKS to JsonPrimitive(FieldClocks.toJson(merge.clocks)),
            ),
        )
    }

    /** What to do locally once the server transaction of a push has committed. */
    sealed interface PushOutcome {
        /** The row now equals [merged] on the server: fold it into Room, which also clears `dirty`. */
        data class Synced(val merged: JsonObject) : PushOutcome

        /**
         * The row would give a gift away and is not shared for now; [merged] is what the owner's
         * private collection has of it. Folded into Room too, but it stays `dirty`, so that it goes
         * out with the first push after the reveal.
         */
        data class Withheld(val merged: JsonObject) : PushOutcome

        /** The partner has hidden this row: delete the local copy, upload nothing. */
        data object PurgeLocal : PushOutcome

        /** Not ours to upload (secret gift of another uid). Nothing written, nothing changed. */
        data object Skipped : PushOutcome
    }

    class PushPlan(val writes: Map<DocRef, JsonObject?>, val outcome: PushOutcome)

    /**
     * Decides the server writes for one dirty row. Runs inside [RemoteStore.transact], so it is
     * pure apart from [read].
     *
     * @param local the row in wire form.
     * @param uid the signed-in user.
     * @param parentSecretOwner for a split: `secretOwnerUid` of its transaction in the local
     *   database (null when not secret or unknown). Ignored for other collections.
     * @param telltale for a row of [TELLTALE], whether it has to be withheld.
     * @param now epoch ms, used only as the `updatedAt` of a stub.
     */
    fun planPush(
        collection: String,
        local: JsonObject,
        uid: String,
        parentSecretOwner: String?,
        telltale: Telltale,
        now: Long,
        read: (DocRef) -> JsonObject?,
    ): PushPlan {
        val id = requireNotNull(string(local, SyncMeta.ID)) { "row without id in $collection" }
        val sharedRef = DocRef(RemoteCollection(RemoteScope.SHARED, collection), id)

        if (collection in TELLTALE) return planTelltale(sharedRef, local, uid, telltale, now, read)
        if (collection !in SECRET_CAPABLE) {
            val shared = read(sharedRef)
            val merged = mergeDocs(local, shared)
            val writes = if (shared == null || merged != shared) mapOf(sharedRef to merged) else emptyMap()
            return PushPlan(writes, PushOutcome.Synced(merged))
        }

        fun ownerOf(doc: JsonObject): String? =
            if (collection == TRANSACTIONS) secretOwner(doc) else parentSecretOwner

        val localOwner = ownerOf(local)
        if (localOwner != null && localOwner != uid) return PushPlan(emptyMap(), PushOutcome.Skipped)

        val privateRef = DocRef(RemoteCollection(RemoteScope.PRIVATE, collection), id)
        val shared = read(sharedRef)
        val sharedHidden = shared != null && hidesRow(shared)
        if (sharedHidden && secretOwner(shared!!) != uid) return PushPlan(emptyMap(), PushOutcome.PurgeLocal)

        // The private copy matters when the row is (or just stopped being) ours alone. A row that
        // is plainly shared on both sides skips this read.
        val private = if (shared == null || sharedHidden || localOwner == uid) read(privateRef) else null

        var merged = mergeDocs(local, private)
        if (shared != null && !sharedHidden) merged = mergeDocs(merged, shared)

        val writes = LinkedHashMap<DocRef, JsonObject?>()
        when (val owner = ownerOf(merged)) {
            null -> {
                if (shared == null || sharedHidden || merged != shared) writes[sharedRef] = merged
                if (private != null) writes[privateRef] = null
            }
            uid -> {
                if (private == null || merged != private) writes[privateRef] = merged
                if (shared != null && !sharedHidden) writes[sharedRef] = stub(id, uid, now)
            }
            else -> {
                // Cannot happen through the rules (a shared document never names a secret owner),
                // but never upload on behalf of [owner].
                return PushPlan(emptyMap(), PushOutcome.Skipped)
            }
        }
        return PushPlan(writes, PushOutcome.Synced(merged))
    }

    /** [planPush] for a row of [TELLTALE], which goes by [telltale] and not by a field of its own. */
    private fun planTelltale(
        sharedRef: DocRef,
        local: JsonObject,
        uid: String,
        telltale: Telltale,
        now: Long,
        read: (DocRef) -> JsonObject?,
    ): PushPlan {
        val found = read(sharedRef)
        val open = found != null && !hidesRow(found)
        val partners = found != null && !open && secretOwner(found) != uid
        // What the household knows already can go on being shared.
        if (telltale == Telltale.MAYBE && !open && !partners) return PushPlan(emptyMap(), PushOutcome.Withheld(local))
        if (telltale != Telltale.YES && partners) return PushPlan(emptyMap(), PushOutcome.PurgeLocal)

        val privateRef = DocRef(RemoteCollection(RemoteScope.PRIVATE, sharedRef.collection.name), sharedRef.id)
        val private = if (open && telltale != Telltale.YES) null else read(privateRef)
        // What the shared document still says, if anything. Builds up to 13 do not know stubs in
        // these collections and merge their copy of the row back into one of ours.
        val said = found?.takeIf { !partners && it.keys != STUB_KEYS }?.let { JsonObject(it - SECRET_STUB - SECRET_OWNER) }
        var merged = mergeDocs(local, private)
        if (said != null) merged = mergeDocs(merged, said)

        val writes = LinkedHashMap<DocRef, JsonObject?>()
        if (telltale == Telltale.YES) {
            if (merged != private) writes[privateRef] = merged
            if (said != null) writes[sharedRef] = stub(sharedRef.id, uid, now)
            return PushPlan(writes, PushOutcome.Withheld(merged))
        }
        if (merged != found) writes[sharedRef] = merged
        if (private != null) writes[privateRef] = null
        return PushPlan(writes, PushOutcome.Synced(merged))
    }
}
