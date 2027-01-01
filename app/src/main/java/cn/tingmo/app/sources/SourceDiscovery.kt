package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray

internal data class SourceSection(val name: String, val path: String) {
    val ranking
        get() = listOf("榜", "排行", "热门", "人气", "推荐", "畅销", "点击", "评分").any { it in name }
}

internal fun discoveryLines(raw: String): List<Pair<String, String>> {
    if (raw.startsWith("[")) {
        val rows = parseSourceJson(raw) as? JSONArray ?: return emptyList()
        return (0 until minOf(150, rows.length())).mapNotNull { i ->
            val obj = rows.optJSONObject(i) ?: return@mapNotNull null
            obj.optString("title").trim() to obj.optString("url").trim()
        }
    }
    return raw.replace("&&", "\n")
        .lineSequence()
        .take(150)
        .filter { "::" in it }
        .map { it.substringBefore("::").trim() to it.substringAfter("::").trim() }
        .toList()
}

internal fun SourceRule.staticSections(raw: String): List<SourceSection> {
    return discoveryLines(raw)
        .mapNotNull { (title, path) ->
            val first = path.replace("{{page}}", "1")
            if (
                title.length !in 1..40 ||
                    "::" in title ||
                    title.any { it.isISOControl() } ||
                    path.length !in 1..650 ||
                    first.contains("@js", true) ||
                    first.contains("javascript:", true) ||
                    first.any { it in "{}<>" || it.isISOControl() } ||
                    runCatching { link(base, first) }.isFailure
            )
                null
            else SourceSection(title, path)
        }
        .distinctBy { it.path }
        .take(80)
}

@Composable
internal fun SectionPicker(
    sources: List<SourceRule>,
    ranking: Boolean,
    close: () -> Unit,
    select: (SourceRule, SourceSection) -> Unit,
) {
    Modal(if (ranking) "排行榜" else "分类浏览", close) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
            for (source in sources) {
                val sections = source.sections.filter { it.ranking == ranking }
                if (sections.isEmpty()) continue
                item { Heading(source.name, Modifier.padding(vertical = 9.dp), size = 16) }
                items(sections) { item ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { select(source, item) }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(item.name, Modifier.weight(1f))
                        Icon(Icons.Rounded.ChevronRight, null)
                    }
                }
            }
        }
    }
}
