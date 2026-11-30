package com.jayteealao.trails.testing

import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.QueryDocumentSnapshot
import com.google.firebase.firestore.QuerySnapshot
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Transaction
import com.google.firebase.firestore.WriteBatch
import io.mockk.every
import io.mockk.mockk

/**
 * A Firestore stand-in that keeps committed docs in a map keyed by path, for JVM tests
 * of the real backup service.
 *
 * Batches record each `set(ref, data, options)` and apply them to [docs] on `commit()`,
 * merging fields as `SetOptions.merge()` does. A collection's `get()` serves the docs
 * stored directly under its path as query snapshots (`id`, `data`); `toObject` is never
 * stubbed, so the code under test has to read the stored maps. A collection's
 * `whereGreaterThan(field, value).get()` serves the docs under it whose numeric [field] is
 * greater than [value] (a doc without the field is left out, as Firestore does), and fails
 * like `get()` for a path in [failingReads]. A field map is stored as
 * it is; any other written object is stored under the key `"object"`.
 *
 * `runTransaction(function)` runs the function once over a transaction whose `get(ref)` reads
 * the doc stored at the ref's path (`id`, `exists()`, `data`) and whose `set(ref, data)` (no
 * options) records a replace; after the function returns, the recorded sets replace the docs
 * (never a merge) and are appended to [commits] as one entry, and its result is returned. With
 * [failingTransactions] it fails with no write. Contention retries are not modelled.
 *
 * References are cached per path, so a test can verify calls on
 * [document]`(path)` / [collection]`(path)`.
 */
class MapBackedFirestore(uid: String = "u1") {
    val firestore: FirebaseFirestore = mockk()
    val auth: FirebaseAuth = mockk()

    /** Committed docs by path. */
    val docs = linkedMapOf<String, Map<String, Any?>>()

    /** One entry per committed batch: the doc paths it set, in order. */
    val commits = mutableListOf<List<String>>()

    /** Collection paths whose `get()` fails. */
    val failingReads = mutableSetOf<String>()

    /** Whether `runTransaction` fails, with no write. */
    var failingTransactions = false

    private val collections = mutableMapOf<String, CollectionReference>()
    private val documents = mutableMapOf<String, DocumentReference>()

    init {
        val user = mockk<FirebaseUser>()
        every { user.uid } returns uid
        every { auth.currentUser } returns user
        every { firestore.collection(any()) } answers { collection(firstArg()) }
        every { firestore.batch() } answers { newBatch() }
        every { firestore.runTransaction(any<Transaction.Function<Any?>>()) } answers {
            runTransaction(firstArg())
        }
    }

    fun collection(path: String): CollectionReference = collections.getOrPut(path) {
        val ref = mockk<CollectionReference>()
        every { ref.path } returns path
        every { ref.document(any()) } answers { document("$path/${firstArg<String>()}") }
        every { ref.get() } answers { query(path) }
        every { ref.whereGreaterThan(any<String>(), any()) } answers {
            val field = firstArg<String>()
            val after = (secondArg<Any>() as Number).toDouble()
            val filtered = mockk<Query>()
            every { filtered.get() } answers {
                query(path) { data -> ((data[field] as? Number)?.toDouble() ?: return@query false) > after }
            }
            filtered
        }
        ref
    }

    fun document(path: String): DocumentReference = documents.getOrPut(path) {
        val ref = mockk<DocumentReference>()
        every { ref.path } returns path
        every { ref.id } returns path.substringAfterLast('/')
        every { ref.collection(any()) } answers { collection("$path/${firstArg<String>()}") }
        ref
    }

    /** Docs stored directly under [collectionPath], keyed by doc id. */
    fun docsUnder(collectionPath: String): Map<String, Map<String, Any?>> =
        docs.filterKeys { it.startsWith("$collectionPath/") && '/' !in it.removePrefix("$collectionPath/") }
            .mapKeys { it.key.removePrefix("$collectionPath/") }

    private fun query(
        path: String,
        matches: (Map<String, Any?>) -> Boolean = { true },
    ): Task<QuerySnapshot> {
        if (path in failingReads) return Tasks.forException(IllegalStateException("read failed: $path"))
        val snapshots: List<DocumentSnapshot> = docsUnder(path).filterValues(matches).map { (id, data) ->
            val snap = mockk<QueryDocumentSnapshot>()
            every { snap.id } returns id
            @Suppress("UNCHECKED_CAST") // sdlc-debt: ceiling — Firestore types getData() as Map<String, Any>; the fake stores nullable values as written. Upgrade path: a typed fake store if a non-map value ever needs reading back.
            every { snap.data } returns data as Map<String, Any>
            snap
        }
        val result = mockk<QuerySnapshot>()
        every { result.documents } returns snapshots
        every { result.isEmpty } returns snapshots.isEmpty()
        every { result.size() } returns snapshots.size
        return Tasks.forResult(result)
    }

    private fun runTransaction(function: Transaction.Function<Any?>): Task<Any?> {
        if (failingTransactions) return Tasks.forException(IllegalStateException("transaction failed"))
        val pending = mutableListOf<Pair<String, Map<String, Any?>>>()
        val tx = mockk<Transaction>()
        every { tx.get(any()) } answers {
            val ref = firstArg<DocumentReference>()
            val stored = docs[ref.path]
            val snap = mockk<DocumentSnapshot>()
            every { snap.id } returns ref.id
            every { snap.exists() } returns (stored != null)
            @Suppress("UNCHECKED_CAST") // sdlc-debt: ceiling — Firestore types getData() as Map<String, Any>?; the fake stores nullable values as written. Upgrade path: a typed fake store if a non-map value ever needs reading back.
            every { snap.data } returns stored as Map<String, Any>?
            snap
        }
        every { tx.set(any<DocumentReference>(), any<Any>()) } answers {
            val ref = firstArg<DocumentReference>()
            val data = secondArg<Any>()
            @Suppress("UNCHECKED_CAST") // sdlc-debt: ceiling — the fake trusts that written field maps are Map<String, Any?>; anything else is wrapped. Upgrade path: a typed fake store if a non-map value ever needs reading back.
            pending += ref.path to ((data as? Map<String, Any?>) ?: mapOf("object" to data))
            tx
        }
        val result = function.apply(tx)
        pending.forEach { (path, fields) -> docs[path] = fields }
        if (pending.isNotEmpty()) commits += pending.map { it.first }
        return Tasks.forResult(result)
    }

    private fun newBatch(): WriteBatch {
        val pending = mutableListOf<Pair<String, Map<String, Any?>>>()
        val batch = mockk<WriteBatch>()
        every { batch.set(any<DocumentReference>(), any<Any>(), any<SetOptions>()) } answers {
            val ref = firstArg<DocumentReference>()
            val data = secondArg<Any>()
            @Suppress("UNCHECKED_CAST") // sdlc-debt: ceiling — the fake trusts that written field maps are Map<String, Any?>; anything else is wrapped. Upgrade path: a typed fake store if a non-map value ever needs reading back.
            pending += ref.path to ((data as? Map<String, Any?>) ?: mapOf("object" to data))
            batch
        }
        every { batch.commit() } answers {
            pending.forEach { (path, fields) -> docs[path] = docs[path].orEmpty() + fields }
            commits += pending.map { it.first }
            pending.clear()
            Tasks.forResult(null)
        }
        return batch
    }
}
