package com.volt1.recorder

/** Persisted description of one track (no runtime objects). */
data class TrackSpec(
    val baseUri: String,
    val name: String,
    val mix: TrackMix = TrackMix(),
    val fx: TrackEffects = TrackEffects(),
    /** Position of the clip on the timeline, in frames. */
    val offsetFrames: Long = 0L
)

/** Persisted project: up to [Mixer.MAX_TRACKS] tracks and the active one. */
data class ProjectSpec(
    val tracks: List<TrackSpec>,
    val active: Int
) {
    /** Simple line format (no JSON dependency, testable on the JVM). */
    fun encode(): String = buildString {
        append("volt1-project 1\n")
        append("active ").append(active).append('\n')
        for (t in tracks) {
            append("track ")
            append(escape(t.baseUri)).append('\t')
            append(escape(t.name)).append('\t')
            append(t.mix.gainDb).append('\t')
            append(t.mix.pan).append('\t')
            append(if (t.mix.mute) 1 else 0).append('\t')
            append(if (t.mix.solo) 1 else 0).append('\t')
            append(t.fx.encode()).append('\t')
            append(t.offsetFrames).append('\n')
        }
    }

    companion object {
        val EMPTY = ProjectSpec(emptyList(), 0)

        /** 24 hours at 48 kHz: guards against corrupt values. */
        const val MAX_OFFSET_FRAMES = 48_000L * 86_400L

        /** Returns [EMPTY] for anything it cannot read. */
        fun decode(text: String?): ProjectSpec {
            if (text.isNullOrBlank()) return EMPTY
            val lines = text.lines()
            if (lines.firstOrNull() != "volt1-project 1") return EMPTY
            var active = 0
            val tracks = mutableListOf<TrackSpec>()
            for (line in lines.drop(1)) {
                when {
                    line.startsWith("active ") -> active = line.removePrefix("active ").toIntOrNull() ?: 0
                    line.startsWith("track ") -> {
                        val f = line.removePrefix("track ").split('\t')
                        if (f.size < 6) continue
                        tracks += TrackSpec(
                            baseUri = unescape(f[0]),
                            name = unescape(f[1]),
                            mix = TrackMix(
                                gainDb = (f[2].toFloatOrNull() ?: 0f)
                                    .coerceIn(Mixer.MIN_GAIN_DB, Mixer.MAX_GAIN_DB),
                                pan = (f[3].toFloatOrNull() ?: 0f).coerceIn(-1f, 1f),
                                mute = f[4] == "1",
                                solo = f[5] == "1"
                            ),
                            // Older project files have no effects field.
                            fx = TrackEffects.decode(f.getOrNull(6)),
                            offsetFrames = (f.getOrNull(7)?.toLongOrNull() ?: 0L)
                                .coerceIn(0L, MAX_OFFSET_FRAMES)
                        )
                    }
                }
            }
            val limited = tracks.take(Mixer.MAX_TRACKS)
            return ProjectSpec(limited, if (limited.isEmpty()) 0 else active.coerceIn(0, limited.lastIndex))
        }

        private fun escape(s: String) =
            s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

        private fun unescape(s: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        't' -> sb.append('\t'); 'n' -> sb.append('\n'); else -> sb.append(s[i + 1])
                    }
                    i += 2
                } else {
                    sb.append(c); i++
                }
            }
            return sb.toString()
        }
    }
}
