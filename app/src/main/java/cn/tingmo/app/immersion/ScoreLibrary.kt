package cn.tingmo.app

internal const val SCORE_INDEX = "music.tsv"
internal const val EXPANDED_SCORE_DIGEST = "65864df410b170e9ef697963c566a9a56fe1b759ab21db5b289180e6191e0a74"
internal const val SCORE_DIGEST = "9b620b892c707b15feb9426b303b4610ebed510d2fc61897264e21b2b80aa7a0"
internal const val LEGACY_SCORE_DIGEST = "6131babe8143afb25d8f0f3ddd08bdd48d04fa71bb957b3860edc62558bc933f"
internal val extraScore = Regex("bg_[a-z0-9_]{1,48}")

internal data class MusicTrack(
    val name: String,
    val mood: String,
    val seconds: Int,
    val category: String = "",
)

internal class ScoreLibrary(
    val tracks: Map<String, MusicTrack>,
    val hashes: Map<String, String>,
) {
    val names = tracks.mapValues { it.value.name }

    companion object {
        val Empty = ScoreLibrary(emptyMap(), emptyMap())
        val Original = ScoreLibrary(
            mapOf(
                "calm" to MusicTrack("静谧", "宁静、休憩", 25),
                "tense" to MusicTrack("悬念", "疑惑、危机", 25),
                "tender" to MusicTrack("温情", "重逢、和解", 25),
            ),
            emptyMap(),
        )

        fun parse(index: String): ScoreLibrary {
            val tracks = linkedMapOf<String, MusicTrack>()
            val hashes = mutableMapOf<String, String>()
            val names = mutableSetOf<String>()
            val sha = Regex("[0-9a-f]{64}")
            for (line in index.lineSequence().filter { it.isNotEmpty() }) {
                val fields = line.split('\t')
                require(fields.size == 5 || fields.size == 6)
                val (id, hash, name, mood, seconds) = fields
                require(id in scoreIds || extraScore.matches(id))
                require(id !in tracks && sha.matches(hash) && names.add(name))
                require(name.length in 1..32 && mood.length in 1..96 && seconds.toInt() in 5..240)
                val category = fields.getOrNull(5).orEmpty()
                require(fields.size == 5 || category.length in 1..32)
                tracks[id] = MusicTrack(name, mood, seconds.toInt(), category)
                hashes[id] = hash
            }
            require(tracks.size in 1..200)
            return ScoreLibrary(tracks, hashes)
        }
    }
}
