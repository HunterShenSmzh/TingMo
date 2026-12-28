package cn.tingmo.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun Actor.binding(hub: Boolean, modelId: String = BREEZE_MODEL) =
    if (hub) hubBinding(modelId) else voice

internal fun Library.boundVoice(
    book: Long,
    role: String,
    hub: Boolean,
    modelId: String = BREEZE_MODEL,
) =
    readableDatabase
        .rawQuery(
            "SELECT voice,breeze FROM roles WHERE book=? AND name=?",
            arrayOf(book.toString(), role),
        )
        .use {
            check(it.moveToFirst()) { "角色已变更，请重新选择" }
            if (hub) hubBindings(it.getString(1))[modelId].orEmpty() else it.getString(0)
        }

private const val affected =
    """ FROM lines l JOIN chapters c ON c.id=l.ch
    WHERE c.book=? AND (c.hub_model=? OR EXISTS
        (SELECT 1 FROM role_readers rr WHERE rr.book=c.book AND rr.role=l.role)) AND l.clip!='' AND l.prior_voice!=''
    AND NOT EXISTS (SELECT 1 FROM production_solo s WHERE s.ch=c.id)"""

/**
 * A count per role, not a count of all dialogue. A partially synthesized chapter can contribute one
 * line.
 */
internal fun Library.revoiceCounts(
    book: Long,
    hub: Boolean,
    actors: List<Actor>,
    modelId: String = BREEZE_MODEL,
): Map<String, Int> {
    val pins = roleReaders(book)
    val current = actors.associate {
        val scope = pins[it.name]?.scope ?: if (hub) modelId else ""
        it.name to it.binding(scope.isNotEmpty(), scope).digest()
    }
    val counts = mutableMapOf<String, Int>()
    readableDatabase
        .rawQuery(
            "SELECT l.role,l.prior_voice,count(*) $affected GROUP BY l.role,l.prior_voice",
            arrayOf(book.toString(), if (hub) modelId else ""),
        )
        .use { rows ->
            while (rows.moveToNext()) {
                val role = rows.getString(0)
                if (rows.getString(1) != current[role])
                    counts[role] = (counts[role] ?: 0) + rows.getInt(2)
            }
        }
    return counts
}

internal data class RevoicePlan(
    val book: Long,
    val role: String,
    val engine: String,
    val voiceTag: String,
    val chapters: List<Long>,
    val count: Int,
    val characters: Long,
    val estimate: Double,
    val signature: String,
) {
    fun progress(ch: Long = 0, step: String = "准备重配", done: Int = 0) =
        Progress(ch, "重配 · $role", step, done, count, book)
}

internal fun List<TextRule>.silences(c: Cue) =
    c.speech.isBlank() &&
        c.clip.isEmpty() &&
        any { it.enabled(VOICE) } &&
        clean(c.text, VOICE).let {
            it != c.text && it.codePoints().noneMatch(Character::isLetterOrDigit)
        }

// Fish rejects punctuation-only inputs. Preserve the script row and timing even for "……".
internal fun List<TextRule>.silences(c: Cue, cfg: Options): Boolean {
    if (silences(c)) return true
    if (!cfg.usesFish) return false
    val line = forSpeech(c)
    return line.speech.ifBlank { line.text }.codePoints().noneMatch(Character::isLetterOrDigit)
}

internal fun Library.revoiceLines(
    ch: Long,
    role: String,
    tag: String,
    rules: List<TextRule>,
    cfg: Options,
): Pair<List<Cue>, List<Cue>> {
    // Only the in-memory work list is marked unrendered. Existing files stay playable until commit.
    val (silent, lines) =
        oldClips(ch, role, tag)
            .map { it.copy(clip = "", size = 0, duration = 0) }
            .partition { rules.silences(it, cfg) }
    return silent to lines.map(rules::forSpeech)
}

/** Only carry IDs and totals across the confirmation, never retain a whole book of requests. */
internal suspend fun Library.revoicePlan(book: Long, role: String, cfg: Options): RevoicePlan {
    val routing = roleRouting(book, forVolume(book, cfg.copy(singleVoice = "")))
    val effective = routing[role]
    val voice = boundVoice(book, role, effective.externalVoice, effective.voiceScope)
    check(voice.isNotBlank() || role in routing.pins) { "请先为$role 选定音色" }
    if (role in routing.pins) effective.validateRoleReader(role)
    check(effective.speechReady) { "请先在设置中配置 ${effective.engineName}" }
    if (effective.usesHub) effective.hub.validate()
    val tag = voice.digest()
    val ids =
        readableDatabase
            .rawQuery(
                "SELECT DISTINCT c.id $affected AND l.role=? AND l.prior_voice!=? ORDER BY c.num",
                arrayOf(book.toString(), cfg.voiceScope, role, tag),
            )
            .use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getLong(0)) }
            }
    check(ids.isNotEmpty()) { "没有待重配的旧音频" }
    val rules = filters(book)
    var count = 0
    var characters = 0L
    var estimate = 0.0
    val cache = EstimatedCache(this)
    val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
    fun include(s: String) {
        fingerprint.update(s.toByteArray())
        fingerprint.update(0)
    }
    include(book.toString())
    include(role)
    include(effective.engineName)
    include(effective.productionRoute())
    include(tag)
    for (id in ids) {
        currentCoroutineContext().ensureActive()
        val (silent, lines) = revoiceLines(id, role, tag, rules, effective)
        count += lines.size + silent.size
        include(id.toString())
        include(lines.joinToString(",") { it.id.toString() })
        include(silent.joinToString(",") { it.id.toString() })
        if (voice.isBlank()) {
            for (line in lines) {
                val input = effective.provider.input(line, effective)
                include(input)
                val size = if (effective.usesFish) input.toByteArray().size else input.characters()
                characters += size
                estimate += effective.speechCharge(size).high
            }
            continue
        }
        for (take in Takes.plan(lines, mapOf(role to voice), effective)) {
            val req = take.request
            include(req.cacheKey)
            if (cache.hit(take)) continue
            characters += req.characters
            estimate +=
                effective.speechCharge(
                        req.characters,
                        req.hubModel.ifEmpty { req.body.optString("model") },
                    )
                    .high
        }
    }
    include(estimate.toString())
    val signature = fingerprint.digest().joinToString("") { "%02x".format(it) }
    return RevoicePlan(book, role, effective.engineName, tag, ids, count, characters, estimate, signature)
}
