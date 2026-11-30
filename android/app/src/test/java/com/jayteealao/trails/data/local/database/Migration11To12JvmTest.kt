package com.jayteealao.trails.data.local.database

import android.app.Application
import android.content.Context
import androidx.room3.Room
import androidx.room3.executeSQL
import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.jayteealao.trails.data.search.FtsMatchQuery
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The tag columns version 12 dropped; the older migration tests compare only the kept ones. */
internal val TAG_COLUMNS_DROPPED_AT_12 = setOf("sortId", "type")

/**
 * A version 11 library opens in the current app with every tag kept as an applied manual tag,
 * the unused tag columns gone, the reader's tags of live articles seeded as the approved
 * vocabulary stamped with the upgrade time and pending a push, a `vocabulary_seed` cursor
 * holding that same time, and every other table unchanged.
 *
 * The version 11 file is built on the host from the exported version 11 schema with the
 * bundled engine, then opened through [configureAppDatabase] exactly as the app opens it, so
 * Room runs the 11 to 12 migration and validates every table against the current schema.
 * The instrumented [MigrationTest] case checks the same step on a device.
 */
@RunWith(RobolectricTestRunner::class)
// Plain Application so Robolectric does not boot the Hilt app, whose onCreate starts Firebase.
@Config(sdk = [33], application = Application::class)
class Migration11To12JvmTest {

    private val dbName = "migration-11-12-jvm"
    private lateinit var context: Context
    private lateinit var schema11: JSONObject

    private val unchangedTables = listOf("article", "article_images", "article_authors", "sync_state")

    /** itemId to deleted, as seeded. */
    private val articles = linkedMapOf("a" to false, "b" to false, "deleted" to true)

    private val tags = listOf("a" to "rust", "a" to "kotlin", "b" to "rust", "deleted" to "gone")

    /** itemId to tag of the library whose only tagged article is deleted. */
    private val deletedOnlyTags = listOf("deleted" to "gone")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(dbName)
        context.getSharedPreferences("db_migrations", Context.MODE_PRIVATE).edit().clear().commit()
        schema11 = JSONObject(schemaFile(11).readText()).getJSONObject("database")
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    @Test
    fun version11Library_migratesTo12_keepsEveryTagAsAppliedManual_andSeedsTheVocabulary() = runTest {
        val before = createVersion11Library()
        assertEquals(4, before.getValue("article_tags").size)

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .configureAppDatabase(context)
            .build()
        try {
            // The first DAO call opens the database: Room migrates 11 to 12 and validates the schema.
            val beforeOpen = System.currentTimeMillis()
            assertEquals(2, db.articleDao().countAllArticles())
            val afterOpen = System.currentTimeMillis()

            db.useReaderConnection { connection ->
                assertEquals(listOf("12"), connection.usePrepared("PRAGMA user_version") { it.texts() })
                // Every tag row is kept, with its key, as an applied manual tag with no score.
                assertEquals(
                    listOf(
                        listOf("a", "kotlin", "applied", "manual", null, "0", "0"),
                        listOf("a", "rust", "applied", "manual", null, "0", "0"),
                        listOf("b", "rust", "applied", "manual", null, "0", "0"),
                        listOf("deleted", "gone", "applied", "manual", null, "0", "0"),
                    ),
                    connection.usePrepared(
                        "SELECT itemId, tag, state, origin, probability, updatedAt, pendingPush " +
                            "FROM article_tags ORDER BY itemId, tag"
                    ) { it.rows(7) },
                )
                assertEquals(
                    emptyList<String>(),
                    connection.usePrepared(
                        "SELECT name FROM pragma_table_info('article_tags') WHERE name IN ('sortId', 'type')"
                    ) { it.texts() },
                )
                for (table in unchangedTables) {
                    val columns = columns(schema11, table)
                    assertEquals(
                        "rows of $table",
                        before.getValue(table),
                        connection.usePrepared(selectAll(table, columns)) { it.rows(columns.size) },
                    )
                }
                // The tags of live articles are the approved vocabulary, pending a push and stamped
                // with the upgrade time; the deleted article's tag is not.
                val vocabulary = connection.usePrepared(
                    "SELECT name, state, origin, pendingPush, createdAt, updatedAt FROM tag_vocabulary ORDER BY name"
                ) { it.rows(6) }
                assertEquals(
                    listOf(
                        listOf("kotlin", "approved", "manual", "1"),
                        listOf("rust", "approved", "manual", "1"),
                    ),
                    vocabulary.map { it.take(4) },
                )
                val seededAt = vocabulary.first()[4]!!.toLong()
                assertTrue("seeded at $seededAt, opened $beforeOpen..$afterOpen", seededAt in beforeOpen..afterOpen)
                for (row in vocabulary) {
                    assertEquals("createdAt of ${row[0]}", seededAt.toString(), row[4])
                    assertEquals("updatedAt of ${row[0]}", seededAt.toString(), row[5])
                }
                // The seed cursor holds the same time, so the sync can tell these rows from a later change.
                assertEquals(
                    listOf(listOf(SyncCursor.VOCABULARY_SEED, seededAt.toString())),
                    connection.usePrepared("SELECT name, value FROM sync_cursor ORDER BY name") { it.rows(2) },
                )
                assertEquals("vocabulary_seed", SyncCursor.VOCABULARY_SEED)
            }
            // Raises an error when the index and the content table disagree.
            db.useWriterConnection { it.executeSQL("INSERT INTO article_fts(article_fts) VALUES('integrity-check')") }
            assertEquals(
                listOf("a"),
                db.articleDao().searchArticlesRanked(FtsMatchQuery.build("roses")!!, 100).map { it.itemId },
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun version11Library_withOnlyADeletedArticleTagged_migratesWithAnEmptyVocabulary_andNoSeedCursor() = runTest {
        createVersion11Library(deletedOnlyTags)

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .configureAppDatabase(context)
            .build()
        try {
            assertEquals(2, db.articleDao().countAllArticles())
            db.useReaderConnection { connection ->
                assertEquals(listOf("12"), connection.usePrepared("PRAGMA user_version") { it.texts() })
                assertEquals(listOf("0"), connection.usePrepared("SELECT COUNT(*) FROM tag_vocabulary") { it.texts() })
                assertEquals(listOf("0"), connection.usePrepared("SELECT COUNT(*) FROM sync_cursor") { it.texts() })
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun version11Library_withTagsKeyedByResolvedId_seedsThoseOfLiveArticlesOnly() = runTest {
        // "r2" is the resolvedId of the live article "b", "r3" that of the deleted one.
        createVersion11Library(listOf("r2" to "resolved", "r3" to "gone"))

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .configureAppDatabase(context)
            .build()
        try {
            assertEquals(2, db.articleDao().countAllArticles())
            db.useReaderConnection { connection ->
                assertEquals(listOf("resolved"), connection.usePrepared("SELECT name FROM tag_vocabulary") { it.texts() })
            }
        } finally {
            db.close()
        }
    }

    /** Creates the version 11 file from `11.json` and fills it; returns every row of each seeded table. */
    private fun createVersion11Library(
        tags: List<Pair<String, String>> = this.tags,
    ): Map<String, List<List<String?>>> {
        val path = context.getDatabasePath(dbName)
        path.parentFile?.mkdirs()
        val connection = BundledSQLiteDriver().open(path.absolutePath)
        try {
            val entities = schema11.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                connection.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                entity.optJSONArray("indices")?.let { indices ->
                    for (j in 0 until indices.length()) {
                        connection.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                entity.optJSONArray("contentSyncTriggers")?.let { triggers ->
                    for (j in 0 until triggers.length()) connection.execSQL(triggers.getString(j))
                }
            }
            val setup = schema11.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) connection.execSQL(setup.getString(i))
            connection.execSQL("PRAGMA user_version = 11")

            articles.entries.forEachIndexed { index, (id, deleted) -> connection.insertArticle(index + 1, id, deleted) }
            for ((id, tag) in tags) {
                connection.execSQL("INSERT INTO article_tags (itemId, tag, sortId, type) VALUES ('$id', '$tag', 1, 'user')")
            }
            connection.execSQL(
                "INSERT INTO article_images (imageId, itemId, src, width, height, credit, caption) " +
                    "VALUES ('img1', 'a', 'https://example.com/1.png', 640, 480, 'Ann', 'Caption 1')"
            )
            connection.execSQL(
                "INSERT INTO article_authors (authorId, itemId, name, url) VALUES ('au1', 'a', 'Ann', 'https://example.com/ann')"
            )
            connection.execSQL("INSERT INTO sync_state (itemId, backed_up_at, sync_failures) VALUES ('a', 5000, 0), ('b', NULL, 2)")

            assertEquals(listOf("11"), connection.texts("PRAGMA user_version"))
            val tables = unchangedTables + "article_tags"
            return tables.associateWith { connection.dumpTable(it, columns(schema11, it)) }
        } finally {
            connection.close()
        }
    }

    /** Article [n] with [id]; "a"'s title holds the only "roses". */
    private fun SQLiteConnection.insertArticle(n: Int, id: String, deleted: Boolean) {
        val deletedAt = if (deleted) "${7_000 + n}" else "NULL"
        val title = if (id == "a") "Roses in winter" else "Title $n"
        execSQL(
            "INSERT INTO article (itemId, resolvedId, title, givenTitle, url, givenUrl, normalized_url, excerpt, " +
                "wordCount, favorite, status, hasImage, hasVideo, hasAudio, sortId, timeAdded, timeUpdated, timeFavorited, " +
                "listenDurationEstimate, text, articleId, resolved, deleted_at, archived_at, text_source) " +
                "VALUES ('$id', 'r$n', '$title', '$title', 'https://example.com/$id', " +
                "'https://example.com/$id', 'https://example.com/$id', 'About $n', 120, NULL, '0', 1, 0, 0, $n, " +
                "${1_000 + n}, ${2_000 + n}, 0, 60, 'Body of article $n', 'p$n', 1, $deletedAt, NULL, 'warg')"
        )
    }

    private fun columns(schema: JSONObject, table: String): List<String> {
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            if (entity.getString("tableName") != table) continue
            val fields = entity.getJSONArray("fields")
            return (0 until fields.length()).map { fields.getJSONObject(it).getString("columnName") }
        }
        error("table $table is not in the schema")
    }

    private fun SQLiteConnection.dumpTable(table: String, columns: List<String>): List<List<String?>> =
        prepare(selectAll(table, columns)).use { it.rows(columns.size) }

    private fun selectAll(table: String, columns: List<String>): String {
        val list = columns.joinToString(", ") { "`$it`" }
        return "SELECT $list FROM `$table` ORDER BY $list"
    }

    private fun SQLiteStatement.rows(columnCount: Int): List<List<String?>> = buildList {
        while (step()) add((0 until columnCount).map { if (isNull(it)) null else getText(it) })
    }

    private fun SQLiteStatement.texts(): List<String> = buildList { while (step()) add(getText(0)) }

    private fun SQLiteConnection.texts(sql: String): List<String> = prepare(sql).use { it.texts() }

    /** The exported schema of [version]; Gradle runs unit tests from the module directory. */
    private fun schemaFile(version: Int): File {
        val relative = "schemas/com.jayteealao.trails.data.local.database.AppDatabase/$version.json"
        return listOf(File(relative), File("app/$relative")).firstOrNull { it.isFile }
            ?: error("schema $relative not found from ${File(".").absolutePath}")
    }
}
