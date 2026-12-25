package fieldvoice.capture.sdk.replay

/** Compares a [ReplayOutcome] with its case's [ReplayExpect]; every mismatch is one line. */
object ReplayCheck {
    fun failures(expect: ReplayExpect, o: ReplayOutcome): List<String> = buildList {
        val a = o.audio
        fun s(frame: Long) = "%.2f s".format(frame / 16_000.0)
        fun inside(frame: Long?, w: Window) = frame != null && frame in a.frame(w.from)..a.frame(w.to)
        fun window(w: Window) = "$w = ${s(a.frame(w.from))}..${s(a.frame(w.to))}"

        if (o.sessions.size != expect.sessions.size) add("sessions: expected ${expect.sessions.size}, got ${o.sessions.size}")
        expect.sessions.zip(o.sessions).forEachIndexed { i, (e, got) ->
            val p = "session ${i + 1}"
            e.trigger?.let { if (it != got.trigger) add("$p trigger: expected $it, got ${got.trigger}") }
            e.start?.let { if (!inside(got.startFrame, it)) add("$p start ${s(got.startFrame)} not in ${window(it)}") }
            e.endReason?.let { if (it != got.endReason) add("$p end reason: expected $it, got ${got.endReason}") }
            e.end?.let { if (!inside(got.endFrame, it)) add("$p end ${got.endFrame?.let(::s)} not in ${window(it)}") }
            e.chunks?.let { if (got.chunks !in it) add("$p chunks: expected $it, got ${got.chunks}") }
            e.epochs?.let { if (it != got.epochs) add("$p chunk epochs: expected $it, got ${got.epochs}") }
            e.events.forEach { (type, n) -> (got.events[type] ?: 0).let { if (it != n) add("$p '$type' events: expected $n, got $it") } }
            e.urgent?.let { if (it != got.urgent) add("$p urgent: expected $it, got ${got.urgent}") }
        }
        expect.finalState?.let { if (it != o.finalState) add("final state: expected $it, got ${o.finalState}") }
        expect.states?.let { if (it != o.states) add("states: expected $it, got ${o.states}") }
        expect.pauses?.let { if (it != o.pauses) add("pauses: expected $it, got ${o.pauses}") }
        expect.wakesIgnored?.let { n -> o.wakes.count { it.ignored != null }.let { if (it != n) add("ignored wakes: expected $n, got $it") } }
        expect.earcons.forEach { (kind, windows) ->
            val got = o.earcons[kind].orEmpty()
            if (got.size != windows.size) add("'$kind' earcons: expected ${windows.size}, got ${got.size} at ${got.map(::s)}")
            else windows.zip(got).forEach { (w, f) -> if (w != null && !inside(f, w)) add("'$kind' earcon at ${s(f)} not in ${window(w)}") }
        }
        expect.said.filterNot { it in o.said }.forEach { add("never said '$it' (said ${o.said})") }
        expect.notSaid.filter { it in o.said }.forEach { add("said '$it'") }
        expect.review?.let { r ->
            val rv = o.review
            r.revisions?.let { if (it != rv.revisions) add("review revisions: expected $it, got ${rv.revisions}") }
            r.deferred?.let { if (it != rv.deferred) add("review deferrals: expected $it, got ${rv.deferred}") }
            r.commands?.let { if (it != rv.commands) add("review commands: expected $it, got ${rv.commands}") }
            val cuts = rv.lines.mapNotNull { it.cutAt }
            if (r.notCut && cuts.isNotEmpty()) add("read-back cut at ${cuts.map(::s)}, expected never")
            r.cut?.let { w -> if (cuts.size != 1 || !inside(cuts[0], w)) add("read-back cut at ${cuts.map(::s)}, expected once in ${window(w)}") }
            r.lines?.let { want ->
                val got = rv.lines.map { it.text }
                if (want.size != got.size || want.zip(got).any { (w, g) -> !g.startsWith(w) }) add("read-back lines: expected $want, got $got")
            }
        }
    }

    /** One line per Session and keyword, for the report and the failure message. */
    fun describe(o: ReplayOutcome): String = buildString {
        fun s(frame: Long?) = frame?.let { "%.2f".format(it / 16_000.0) } ?: "-"
        append("${o.case}/${o.voice}: final ${o.finalState}, states ${o.states}, pauses ${o.pauses}\n")
        o.sessions.forEachIndexed { i, x ->
            append("  session ${i + 1}: ${x.trigger} ${s(x.startFrame)}–${s(x.endFrame)} s, ${x.endReason}, ${x.chunks} chunks, epochs ${x.epochs}, ${x.sealed}, events ${x.events.toSortedMap()}\n")
        }
        append("  heard: ${o.wakes.joinToString { "${it.keywordId}@${s(it.endFrame)}${it.ignored?.let { r -> "($r)" } ?: ""}" }}\n")
        append("  earcons: ${o.earcons.mapValues { (_, v) -> v.map(::s) }}, said ${o.said}\n")
        if (o.review.lines.isNotEmpty() || o.review.revisions.isNotEmpty()) {
            val r = o.review
            append("  read-back: ${r.lines.joinToString { "\"${it.text.take(40)}…\" ${s(it.startFrame)}–${s(it.endFrame)}${it.cutAt?.let { c -> " cut ${s(c)}" } ?: ""}" }}\n")
            append("  review: commands ${r.commands}, echo ignored ${r.echoIgnored}, revisions ${r.revisions}, deferred ${r.deferred}\n")
        }
        append("  labels: ${o.audio.labels.entries.sortedBy { it.value.start }.joinToString { (k, v) -> "$k ${s(v.onset.toLong())}–${s(v.offset.toLong())}" }}")
    }
}
