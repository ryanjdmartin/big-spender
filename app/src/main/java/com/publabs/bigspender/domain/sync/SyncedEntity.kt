package com.publabs.bigspender.domain.sync

/**
 * Columns every row that syncs between phones carries.
 *
 * - [id]: UUID string, the document id in Firestore. Seeded rows use deterministic (name-based) ids.
 * - [updatedAt]: epoch ms of the last local or merged change (wall part of the newest field clock).
 * - [deleted]: tombstone. Rows are never physically removed; read queries filter tombstones out.
 * - [fieldClocks]: JSON object `{"fieldName": "<Hlc string>"}` recording when each field last changed.
 *   A field with no entry has never been edited since the row was created without a clock (seed data).
 *   A field that is a JSON object of settings also has an entry per key (see `mergeFields`).
 * - [dirty]: local-only flag, true when the row has changes that have not been pushed yet.
 *
 * Every other property of the entity is a "data field" that merges independently by its clock.
 * `deleted` is a data field too, so a delete and a later edit resolve like any other conflict.
 */
interface SyncedEntity {
    val id: String
    val updatedAt: Long
    val deleted: Boolean
    val fieldClocks: String
    val dirty: Boolean
}

/** Names of the bookkeeping properties that are not merged per field. */
object SyncMeta {
    const val ID = "id"
    const val UPDATED_AT = "updatedAt"
    const val FIELD_CLOCKS = "fieldClocks"
    const val DIRTY = "dirty"
    const val DELETED = "deleted"

    /** Not data fields: never stamped, never merged. */
    val NON_DATA_FIELDS: Set<String> = setOf(ID, UPDATED_AT, FIELD_CLOCKS, DIRTY)
}
