package tv.herrin.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/** Public TMDB identities only. File paths, Spider descriptors and credentials have no columns here. */
internal class TmdbWorkKnowledge(private val index: PersonalMediaIndex) {
    companion object {
        fun create(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE official_work(type TEXT NOT NULL, tmdb INTEGER NOT NULL, label TEXT NOT NULL,
                original TEXT NOT NULL, year INTEGER, category TEXT NOT NULL, touched INTEGER NOT NULL,
                PRIMARY KEY(type,tmdb))""")
            db.execSQL("CREATE INDEX official_work_age ON official_work(touched)")
            db.execSQL("ALTER TABLE verified_names ADD COLUMN label TEXT")
            db.execSQL("CREATE INDEX official_names_id ON verified_names(type,tmdb,verified)")
            db.execSQL("CREATE TABLE knowledge_progress(id INTEGER PRIMARY KEY, step INTEGER NOT NULL, next_at INTEGER NOT NULL)")
        }
        private val officialKey = Regex("tmdb-(movie|tv)-([1-9][0-9]{0,8})")
        const val TTL_MS = 90L * 86_400_000
    }

    fun remember(films: List<Film>, aliases: Map<String,List<String>> = emptyMap()) {
        if (films.isEmpty()) return
        val db = index.writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            for (film in films) {
                val key = officialKey.matchEntire(film.id) ?: continue
                if (film.metadataSource != "TMDB") continue
                val type = key.groupValues[1]
                val id = key.groupValues[2].toInt()
                val year = film.year.toIntOrNull() ?: 0
                db.insertWithOnConflict("official_work", null, ContentValues().apply {
                    put("type", type); put("tmdb", id); put("label", film.title.take(120))
                    put("original", film.subtitle.take(120)); put("year", year)
                    put("category", film.category); put("touched", now)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                val labels = (listOf(film.title, film.subtitle) + aliases[film.id].orEmpty()).distinct()
                for (label in labels.take(128)) {
                    val normalized = ArtworkTitle.normalize(PersonalMediaMatching.canonical(label.take(120)))
                    if (normalized.length < 2 || normalized.none(Char::isLetter)) continue
                    db.insertWithOnConflict("verified_names", null, ContentValues().apply {
                        put("title", normalized); put("label", label.take(120)); put("type", type)
                        put("year", year); put("tmdb", id); put("verified", now)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.execSQL("DELETE FROM official_work WHERE rowid IN (SELECT rowid FROM official_work ORDER BY touched DESC LIMIT -1 OFFSET 16000)")
            db.execSQL("DELETE FROM verified_names WHERE rowid IN (SELECT rowid FROM verified_names ORDER BY verified DESC LIMIT -1 OFFSET 80000)")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun aliases(type: String, id: Int): List<String> = index.readableDatabase.rawQuery(
        "SELECT DISTINCT label FROM verified_names WHERE type=? AND tmdb=? AND verified>=? AND label IS NOT NULL ORDER BY verified DESC, label LIMIT 32",
        arrayOf(type, id.toString(), (System.currentTimeMillis() - TTL_MS).toString())).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0)) }
    }

    fun candidates(names: List<String>): List<Film> {
        val keys = names.map { ArtworkTitle.normalize(PersonalMediaMatching.canonical(it)) }.filter { it.length >= 2 }.distinct().take(8)
        if (keys.isEmpty()) return emptyList()
        val args = keys + (System.currentTimeMillis() - TTL_MS).toString()
        val sql = """SELECT DISTINCT w.type,w.tmdb,w.label,w.original,w.year,w.category
            FROM verified_names n JOIN official_work w ON w.type=n.type AND w.tmdb=n.tmdb
            WHERE n.title IN (${keys.joinToString(",") { "?" }}) AND n.verified>=? LIMIT 40"""
        return index.readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            buildList {
                while (c.moveToNext()) add(Film("tmdb-" + c.getString(0) + "-" + c.getInt(1),
                    c.getString(2), c.getString(3), c.getString(5), c.getInt(4).takeIf { it > 0 }?.toString().orEmpty(),
                    "", R.drawable.photofilm_orbit, metadataSource = "TMDB",
                    tmdbTvId = c.getInt(1).takeIf { c.getString(0) == "tv" }))
            }
        }
    }

    fun cursor(): Pair<Int,Long> = index.readableDatabase.rawQuery(
        "SELECT step,next_at FROM knowledge_progress WHERE id=1", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) to c.getLong(1) else 0 to 0L
    }

    fun checkpoint(step: Int, next: Long) {
        index.writableDatabase.execSQL("INSERT OR REPLACE INTO knowledge_progress VALUES(1,?,?)", arrayOf(step, next))
    }
}
