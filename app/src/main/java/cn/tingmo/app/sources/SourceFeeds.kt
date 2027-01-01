package cn.tingmo.app

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun checkSourceSecrets(rules: List<SourceRule>, secrets: List<String>) {
    val forbidden = secrets.filter { it.isNotBlank() }
    require(
        rules.none { rule ->
            rule.fields.values.any { value -> forbidden.any { value.contains(it) } }
        }
    ) {
        "规则中不能含有应用密钥"
    }
}

/**
 * Opt-in. Keep the feed separate from exported profiles and never add or resurrect a host on
 * refresh.
 */
internal class SourceFeeds(context: Context, private val library: Library) {
    private val prefs = context.getSharedPreferences("source-feeds", 0)
    private val lock = Mutex()

    fun subscriptions(): Map<String, Set<String>> =
        prefs.all.entries
            .groupBy({ it.value.toString().substringAfter('\t') }, { it.key })
            .mapValues { it.value.toSet() }

    suspend fun save(rules: List<SourceRule>, url: String?, secrets: List<String>) = lock.withLock {
        checkSourceSecrets(rules, secrets)
        val address =
            url?.trim()?.let {
                val source = it.toHttpUrlOrNull()?.clean()
                require(
                    source != null &&
                        source.query == null &&
                        secrets.none { key -> key.isNotBlank() && it.contains(key) }
                ) {
                    "自动更新仅支持不含参数的公开 HTTPS 直链"
                }
                source.toString()
            }
        library.saveSourceProfiles(rules)
        val time = System.currentTimeMillis()
        prefs.edit {
            for (rule in rules) {
                if (address == null) remove(rule.origin)
                else putString(rule.origin, "$time\t$address")
            }
        }
    }

    suspend fun remove(host: String) = lock.withLock {
        library.setSource(host, null)
        prefs.edit { remove(host) }
    }

    suspend fun unsubscribe(url: String) = lock.withLock {
        val hosts = subscriptions()[url].orEmpty()
        prefs.edit { hosts.forEach { remove(it) } }
    }

    suspend fun refresh(
        secrets: List<String>,
        only: String? = null,
        now: Long = System.currentTimeMillis(),
        fetch: suspend (String) -> SourceImport = { fetchSourceProfiles(it, secrets) },
    ): String {
        var updated = 0
        var missing = 0
        var failed = 0
        for ((url, hosts) in subscriptions()) {
            if (only != null && url != only) continue
            val before = hosts.associateWith { prefs.getString(it, null) }
            if (
                only == null &&
                    before.values.all {
                        val time = it?.substringBefore('\t')?.toLongOrNull() ?: 0
                        now - time in 0 until 86400000L
                    }
            )
                continue
            try {
                val batch = fetch(url)
                val incoming = batch.accepted.associateBy { it.origin }
                lock.withLock {
                    val existing = library.sourceProfiles().associateBy { it.rule.origin }
                    val active = hosts.filter { host ->
                        host in existing &&
                            before[host] != null &&
                            prefs.getString(host, null) == before[host] &&
                            before[host]?.substringAfter('\t') == url
                    }
                    val rules = active.mapNotNull { host ->
                        val old = existing.getValue(host).rule
                        val primary = incoming[host] ?: return@mapNotNull null
                        val choices = batch.alternatives[host]
                        val current =
                            if (choices == null) primary
                            else (listOf(primary) + choices).singleOrNull { it.name == old.name }
                        current?.takeIf { next ->
                            next.searchHost == old.searchHost &&
                                next.otherHosts == old.otherHosts &&
                                (next["referrerOrigin"].isEmpty() ||
                                    next["referrerOrigin"] == old["referrerOrigin"]) &&
                                readingStages.keys.all { key ->
                                    next[key + "Post"].isEmpty() ||
                                        (next[key + "Post"] == old[key + "Post"] &&
                                            next[key] == old[key])
                                } &&
                                next.autoForm == old.autoForm &&
                                (next["form"].isEmpty() ||
                                    (old["form"] == next["form"] &&
                                        old["search"] == next["search"])) &&
                                (old["anonymous"] == "true" || next["anonymous"] != "true") &&
                                (old.searchOnly || !next.searchOnly)
                        }
                    }
                    checkSourceSecrets(rules, secrets)
                    val changed = rules.filter {
                        val previous = existing.getValue(it.origin).rule
                        it.fields != previous.fields ||
                            it.declaredHttpHost != previous.declaredHttpHost
                    }
                    if (changed.isNotEmpty()) library.saveSourceProfiles(changed)
                    updated += changed.size
                    missing += active.size - rules.size
                    prefs.edit { active.forEach { putString(it, "$now\t$url") } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed++
                lock.withLock {
                    prefs.edit {
                        for ((host, old) in before) {
                            if (
                                old != null &&
                                    prefs.getString(host, null) == old &&
                                    old.substringAfter('\t') == url
                            )
                                putString(host, "$now\t$url")
                        }
                    }
                }
            }
        }
        if (only == null && updated + missing + failed == 0) return ""
        return listOfNotNull(
                "书源已更新 $updated 个",
                if (missing > 0) "$missing 个缺失或不兼容，沿用本地规则" else null,
                if (failed > 0) "$failed 个订阅下载失败" else null,
            )
            .joinToString(" · ")
    }
}
