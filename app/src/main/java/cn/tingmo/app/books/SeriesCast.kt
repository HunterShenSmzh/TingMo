package cn.tingmo.app

import androidx.core.database.sqlite.transaction
import org.json.JSONArray

internal data class SeriesPerson(
    val actor: Actor,
    val traits: String = "",
    val relations: String = "",
    val habits: String = "",
) {
    val profile
        get() =
            listOfNotNull(
                    traits.takeIf(String::isNotBlank)?.let { "性格与身份：$it" },
                    relations.takeIf(String::isNotBlank)?.let { "关系：$it" },
                    habits.takeIf(String::isNotBlank)?.let { "语言习惯：$it" },
                )
                .joinToString("；")
}

internal fun Library.seriesPeople(sid: Long): List<SeriesPerson> =
    readableDatabase
        .rawQuery(
            """SELECT name,gender,age,style,aliases,voice,locked,priority,lead,brief,breeze,
        traits,relations,habits FROM series_people WHERE sid=? ORDER BY rowid""",
            arrayOf(sid.toString()),
        )
        .use { c ->
            buildList {
                while (c.moveToNext()) {
                    val aliases = JSONArray(c.getString(4))
                    val actor =
                        Actor(
                            c.getString(0),
                            c.getString(1),
                            c.getString(2),
                            c.getString(3),
                            List(aliases.length()) { aliases.getString(it) },
                            c.getString(5),
                            c.getInt(6) == 1,
                            c.getInt(7),
                            lead = c.getInt(8) == 1,
                            brief = c.getString(9),
                            hubVoices = c.getString(10),
                        )
                    add(SeriesPerson(actor, c.getString(11), c.getString(12), c.getString(13)))
                }
            }
        }

internal fun Library.seriesVoiceIds(book: Long): Set<String> {
    val sid = seriesId(book) ?: return emptySet()
    return seriesPeople(sid).mapNotNullTo(mutableSetOf()) {
        val a = it.actor
        a.voice.takeIf { id -> id.isNotBlank() && (a.locked || a.rank <= 1) }
    }
}

private fun Library.storePerson(sid: Long, person: SeriesPerson) {
    val a = person.actor
    require(listOf(person.traits, person.relations, person.habits).all { it.length <= 120 }) {
        "每项档案最多 120 字"
    }
    writableDatabase.execSQL(
        """INSERT OR REPLACE INTO series_people
        (sid,name,gender,age,style,aliases,voice,locked,priority,lead,brief,breeze,traits,relations,habits)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
        arrayOf<Any>(
            sid,
            a.name,
            a.gender,
            a.age,
            a.style,
            JSONArray(a.aliases).toString(),
            a.voice,
            if (a.locked) 1 else 0,
            a.priority,
            if (a.lead) 1 else 0,
            a.brief,
            a.hubVoices,
            person.traits,
            person.relations,
            person.habits,
        ),
    )
}

private fun Actor.names() = aliases + name

// A shared surname or an alias used by two people is insufficient evidence to merge.
internal fun Collection<SeriesPerson>.match(a: Actor): SeriesPerson? =
    firstOrNull { it.actor.name == a.name }
        ?: singleOrNull { p ->
            a.name in p.actor.aliases || p.actor.name in a.aliases
        }

private fun Actor.withVoicesFrom(source: Actor) =
    copy(voice = source.voice, locked = source.locked, hubVoices = source.hubVoices)

private fun Actor.fillMissing(other: Actor): Actor {
    var result =
        if (voice.isBlank() && other.voice.isNotBlank())
            copy(voice = other.voice, locked = other.locked)
        else this
    for ((model, value) in hubBindings(other.hubVoices)) {
        if (result.hubBinding(model).isBlank()) result = result.withHubBinding(model, value)
    }
    return result
}

internal fun Library.localVoices(book: Long): Set<String> =
    readableDatabase
        .rawQuery("SELECT name FROM series_local WHERE book=? UNION SELECT role FROM role_readers WHERE book=?",
            arrayOf(book.toString(), book.toString()))
        .use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }

private fun Library.makeLocal(book: Long, name: String) =
    writableDatabase.execSQL(
        "INSERT OR IGNORE INTO series_local(book,name) VALUES(?,?)",
        arrayOf<Any>(book, name),
    )

// Called inside the caller's transaction. Only voices are propagated, never cue text or audio.
private fun Library.syncVoices(
    books: List<Long>,
    people: Collection<SeriesPerson>,
    joining: Boolean,
    only: String? = null,
    mossOnly: Boolean = false,
) {
    for (book in books) {
        val exceptions = localVoices(book)
        for (a in cast(book)) {
            if (a.designPending || a.name in exceptions) continue
            val source = people.match(a)?.actor ?: continue
            if (only != null && source.name != only) continue
            val next =
                if (mossOnly) a.copy(voice = source.voice, locked = source.locked)
                else a.withVoicesFrom(source.fillMissing(a))
            if (next == a) continue
            val lockedConflict =
                a.locked && a.voice.isNotBlank() && (next.voice != a.voice || !next.locked)
            val modelConflict =
                hubBindings(a.hubVoices).any { (model, voice) -> next.hubBinding(model) != voice }
            if (joining && (lockedConflict || modelConflict)) {
                makeLocal(book, a.name)
            } else changeActor(book, next, seriesSync = true)
        }
    }
}

internal fun Library.registerSeriesCast(
    sid: Long,
    books: List<Long>,
    source: Long? = null,
    manual: String? = null,
) {
    val people = seriesPeople(sid).associateByTo(linkedMapOf()) { it.actor.name }
    val established = people.keys.toSet()
    var changedVoice = false
    for (book in source?.let { listOf(it) } ?: books) {
        val exceptions = localVoices(book)
        for (a in cast(book)) {
            if (
                a.designPending ||
                    a.name in exceptions ||
                    a.name.startsWith("未具名·") ||
                    a.name == "第一人称说话人"
            )
                continue
            val old = people.values.match(a)
            val actor = old?.actor ?: a.copy(appearances = 0)
            // During initial grouping a deliberate choice outranks an automatic public voice.
            val combined =
                if (
                    source == null &&
                        actor.name !in established &&
                        a.locked &&
                        !actor.locked &&
                        a.voice.isNotBlank()
                )
                    actor.fillMissing(a).copy(voice = a.voice, locked = true)
                else actor.fillMissing(a)
            if (manual == a.name && a.withVoicesFrom(combined) != a) {
                makeLocal(book, a.name)
                continue
            }
            // A newly recognized role can match a profile without changing that profile.
            // Fill its empty bindings even when no series-wide update is necessary.
            if (source != null && old != null) {
                val inherited = a.fillMissing(combined)
                if (inherited != a) changeActor(book, inherited, seriesSync = true)
            }
            val aliases =
                (actor.aliases +
                        a.names().filter { alias ->
                            alias != actor.name &&
                                people.values.none {
                                    it.actor.name != actor.name && alias in it.actor.names()
                                }
                        })
                    .distinct()
                    .take(16)
            val updated =
                (old ?: SeriesPerson(actor)).copy(actor = combined.copy(aliases = aliases))
            if (updated != old) {
                storePerson(sid, updated)
                people[actor.name] = updated
                if (old == null || combined != actor) changedVoice = true
            }
        }
    }
    if (source == null || changedVoice) syncVoices(books, people.values, joining = source == null)
}

internal fun Library.publishCast(book: Long, manual: String? = null) {
    val series = seriesFor(book) ?: return
    registerSeriesCast(series.id, series.books, book, manual)
}

/** A direct edit in the MOSS picker only changes the MOSS binding, never another engine. */
internal fun Library.chooseMossVoice(book: Long, actor: Actor, sid: Long, share: Boolean) {
    writableDatabase.transaction {
        val series = seriesFor(book)
        check(series != null && series.id == sid) { "系列已变更，请重新选择" }
        if (!share) {
            makeLocal(book, actor.name)
            changeActor(book, actor)
            return@transaction
        }
        require(actor.voice.isNotBlank())
        delete("series_local", "book=? AND name=?", arrayOf(book.toString(), actor.name))
        changeActor(book, actor, seriesSync = true)
        recordOrigin(book, actor.name, "", actor.voice, manual = true)
        val previous = seriesPeople(sid).match(actor)
        if (previous != null) {
            val updated = previous.actor.copy(voice = actor.voice, locked = actor.locked)
            storePerson(sid, previous.copy(actor = updated))
            syncVoices(
                series.books - book,
                seriesPeople(sid),
                joining = false,
                only = updated.name,
                mossOnly = true,
            )
        }
        publishCast(book)
    }
    changed()
}

internal data class SeriesVoiceTarget(val book: Long, val role: Actor, val independent: Boolean)

internal fun Library.seriesVoiceTargets(sid: Long, name: String): List<SeriesVoiceTarget> {
    val people = seriesPeople(sid)
    val volumes = allSeries().singleOrNull { it.id == sid }?.books.orEmpty()
    return volumes.flatMap { book ->
        val local = localVoices(book)
        cast(book)
            .filter { people.match(it)?.actor?.name == name }
            .map { SeriesVoiceTarget(book, it, it.name in local) }
    }
}

/** The series owns this choice, even when the opening volume has no lines for this role. */
internal fun Library.bindSeriesVoice(
    sid: Long,
    name: String,
    scope: String,
    value: String,
    includeIndependent: Boolean,
    manual: Boolean = true,
) {
    require(value.isNotBlank()) { "请先选定音色" }
    fun Actor.bound() =
        if (scope.isBlank()) copy(voice = value, locked = true) else withHubBinding(scope, value)
    writableDatabase.transaction {
        val current = seriesPeople(sid).singleOrNull { it.actor.name == name }
        checkNotNull(current) { "角色档案已变更，请重新打开" }
        storePerson(sid, current.copy(actor = current.actor.bound()))
        for ((book, role, independent) in seriesVoiceTargets(sid, name)) {
            if (role.designPending || (independent && !includeIndependent)) continue
            if (independent)
                delete("series_local", "book=? AND name=?", arrayOf(book.toString(), role.name))
            val next = role.bound()
            if (next != role) changeActor(book, next, seriesSync = true)
            recordOrigin(book, role.name, scope, value, manual)
        }
    }
    changed()
}

internal fun Library.analysisCast(book: Long): List<Actor> {
    val local = cast(book)
    val people = seriesPeople(seriesId(book) ?: return local)
    val represented = mutableSetOf<String>()
    val result = local.map { a ->
        val p = people.match(a) ?: return@map a
        represented += p.actor.name
        a.copy(
            profile = p.profile,
            aliases = (a.aliases + p.actor.names()).distinct().filter { it != a.name }.take(16),
        )
    }
    return result +
        people.filter { it.actor.name !in represented }.map { it.actor.copy(profile = it.profile) }
}

// Keep unspoken series characters available to the model without filling every volume's cast.
internal fun Library.volumeCast(book: Long, actors: List<Actor>, used: Set<String>): List<Actor> {
    val sid = seriesId(book) ?: return actors
    val local = cast(book).mapTo(mutableSetOf()) { it.name }
    val catalog = seriesPeople(sid).mapTo(mutableSetOf()) { it.actor.name }
    return actors.filter { it.name in local || it.name in used || it.name !in catalog }
}

internal enum class VoiceChoice {
    KEEP,
    LOCAL,
    FOLLOW,
    SHARE,
}

internal fun Library.savePerson(sid: Long, person: SeriesPerson, book: Long, choice: VoiceChoice) {
    writableDatabase.transaction {
        val volumes = allSeries().single { it.id == sid }.books
        check(book in volumes)
        val people = seriesPeople(sid)
        val old = people.single { it.actor.name == person.actor.name }
        val local = cast(book).singleOrNull { people.match(it) == old }
        if (choice != VoiceChoice.KEEP)
            check(local != null && !local.designPending) { "请先核对本卷的角色绑定" }
        val aliases = person.actor.aliases
        require(aliases.size <= 16 && aliases.all { it.length in 1..20 && it != old.actor.name }) {
            "最多 16 个别名，每个不超过 20 字"
        }
        require(
            (aliases - old.actor.aliases.toSet()).none { name ->
                people.any { it != old && name in it.actor.names() }
            }
        ) {
            "别名已属于其他角色"
        }
        var actor = old.actor.copy(aliases = aliases)
        if (choice == VoiceChoice.LOCAL) makeLocal(book, checkNotNull(local).name)
        if (choice == VoiceChoice.FOLLOW || choice == VoiceChoice.SHARE) {
            checkNotNull(local)
            delete("series_local", "book=? AND name=?", arrayOf(book.toString(), local.name))
            if (choice == VoiceChoice.SHARE) actor = actor.withVoicesFrom(local.fillMissing(actor))
        }
        storePerson(sid, person.copy(actor = actor))
        if (choice == VoiceChoice.SHARE || choice == VoiceChoice.FOLLOW) {
            syncVoices(
                if (choice == VoiceChoice.SHARE) volumes else listOf(book),
                seriesPeople(sid),
                joining = false,
                only = actor.name,
            )
        }
    }
    changed()
}

internal data class Pronunciation(val volume: String = "", val series: String = "")

internal fun Library.pronunciation(book: Long): Pronunciation =
    readableDatabase
        .rawQuery(
            """SELECT d.dict,s.dict FROM books b LEFT JOIN volume_dict d ON d.book=b.id
        LEFT JOIN series_books v ON v.book=b.id LEFT JOIN series s ON s.id=v.sid WHERE b.id=?""",
            arrayOf(book.toString()),
        )
        .use { c ->
            if (c.moveToFirst()) Pronunciation(c.getString(0).orEmpty(), c.getString(1).orEmpty())
            else Pronunciation()
        }

internal fun Library.savePronunciation(book: Long, sid: Long?, value: Pronunciation) {
    Script.dictionary(value.volume)
    Script.dictionary(value.series)
    writableDatabase.transaction {
        check(seriesId(book) == sid) { "系列已变更，请重新打开词典" }
        execSQL(
            "INSERT OR REPLACE INTO volume_dict(book,dict) VALUES(?,?)",
            arrayOf<Any>(book, value.volume),
        )
        if (sid != null)
            execSQL("UPDATE series SET dict=? WHERE id=?", arrayOf<Any>(value.series, sid))
    }
    changed()
}

internal fun Library.forVolume(book: Long, options: Options): Options {
    val dict = pronunciation(book)
    return options.copy(
        bookPronunciations = Script.dictionary(dict.volume) + Script.dictionary(dict.series)
    )
}
