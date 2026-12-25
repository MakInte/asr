package fieldvoice.capture.sdk.state

import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One line of `transitions.csv`: 08 §2.4 kept as data (08 §9.1). */
data class TableRow(
    val line: Int, val row: String, val from: String, val env: String, val event: String,
    val to: String, val effects: List<String>, val note: String,
) {
    override fun toString() = "row $row (line $line): $from [$env] $event"

    companion object {
        fun load(): List<TableRow> {
            val text = checkNotNull(TableRow::class.java.getResource("transitions.csv")) { "transitions.csv missing" }.readText()
            val lines = text.lines()
            check(lines.first() == "row,from,env,event,to,effects,note") { "unexpected header: ${lines.first()}" }
            return lines.drop(1).withIndex().filter { it.value.isNotBlank() }.map { (i, l) ->
                val c = l.split(',', limit = 7)
                check(c.size == 7) { "line ${i + 2}: expected 7 columns, got ${c.size}: $l" }
                TableRow(
                    line = i + 2, row = c[0], from = c[1], env = c[2], event = c[3], to = c[4],
                    effects = if (c[5].trim() == "-") emptyList() else c[5].split(';').map { it.trim() },
                    note = c[6],
                )
            }
        }
    }
}

/** Every row is one exact `Transition` check: the target state and the effect list, in order. */
@RunWith(Parameterized::class)
class TransitionTableTest(private val r: TableRow) {

    @Test fun transition() {
        val (model, params) = ReducerFixtures.withEnv(ReducerFixtures.model(r.from), r.env)
        val t = CaptureReducer(params, ReducerFixtures.FixedIds()).reduce(model, ReducerFixtures.event(r.event))
        assertEquals(r.to, ReducerFixtures.render(t.model.state), "$r: state")
        assertEquals(r.effects, t.effects.mapNotNull(ReducerFixtures::render), "$r: effects")
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun rows(): List<TableRow> = TableRow.load()
    }
}

class TransitionTableCoverageTest {
    /** 08 §2.4's rows, read from the doc itself, so a row added there without a line here fails. */
    private fun specRows(): Set<String> {
        val schemas = File(System.getProperty("fieldvoice.schemasDir") ?: error("fieldvoice.schemasDir not set"))
        val doc = File(schemas.parentFile, "docs/android-research/08-android-app-model.md").readLines()
        val start = doc.indexOfFirst { it.startsWith("### 2.4 Transition table") }
        val end = doc.withIndex().first { it.index > start && it.value.startsWith("### 2.5") }.index
        return doc.subList(start, end).mapNotNull { Regex("""^\| (\d+) \|""").find(it)?.groupValues?.get(1) }.toSet()
    }

    @Test fun `every 08 §2-4 row has at least one line in transitions csv`() {
        val spec = specRows()
        assertEquals((1..64).map { it.toString() }.toSet(), spec, "08 §2.4 changed: update transitions.csv and this check")
        val covered = TableRow.load().map { it.row }.toSet()
        assertEquals(emptySet(), spec - covered, "rows without a test")
        val extras = covered - spec
        assertTrue(extras.all { it.startsWith("x") }, "unknown row ids: ${extras.filterNot { it.startsWith("x") }}")
    }

    @Test fun `no two lines are the same case`() {
        val dup = TableRow.load().groupBy { Triple(it.from, it.env, it.event) }.filterValues { it.size > 1 }
        assertEquals(emptyMap(), dup.mapValues { (_, v) -> v.map { it.line } }, "duplicate cases")
    }
}
