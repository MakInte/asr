package fieldvoice.core.audio

import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import org.junit.Test
import kotlin.test.assertTrue

/**
 * Build-failing guard for 10 §0.1 / ADR-0002: idle audio never reaches disk or network by accident.
 * Nothing reachable from [PcmRing] (fields, public signatures, nested classes) may be serialisable,
 * `Parcelable`, carry a kotlinx serializer, or hold a sample array without its own `toString`.
 * The module side (storage and sync can't see core-audio) is `checkModuleGraph` in the root build.
 */
class PcmRingStructureTest {

    private val roots = listOf(PcmRing::class.java, RingCursor::class.java, RecordingSession::class.java, PreRoll::class.java)

    private fun reachable(): Set<Class<*>> {
        val seen = linkedSetOf<Class<*>>()
        val queue = ArrayDeque(roots)
        fun enqueue(t: Type?) {
            when (t) {
                is Class<*> -> {
                    var c: Class<*> = t
                    while (c.isArray) c = c.componentType!!
                    if (c.name.startsWith("fieldvoice.") && c !in seen) queue += c
                }
                is ParameterizedType -> { enqueue(t.rawType); t.actualTypeArguments.forEach(::enqueue) }
            }
        }
        while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            if (!seen.add(c)) continue
            generateSequence(c) { it.superclass }.forEach { k ->
                k.declaredFields.forEach { enqueue(it.genericType) }
                k.interfaces.forEach(::enqueue)
            }
            c.declaredClasses.forEach(::enqueue)
            c.declaredMethods.filter { !Modifier.isPrivate(it.modifiers) }.forEach { m ->
                enqueue(m.genericReturnType); m.genericParameterTypes.forEach(::enqueue)
            }
            c.declaredConstructors.forEach { k -> k.genericParameterTypes.forEach(::enqueue) }
        }
        return seen
    }

    private fun allSupertypes(c: Class<*>): Set<String> {
        val out = mutableSetOf<String>()
        fun walk(k: Class<*>?) {
            if (k == null || !out.add(k.name)) return
            walk(k.superclass); k.interfaces.forEach(::walk)
        }
        walk(c)
        return out
    }

    @Test fun `nothing reachable from PcmRing can be serialised, parcelled or printed with samples`() {
        val classes = reachable()
        val names = classes.map { it.name }
        // Make sure the walk really reached the parts that hold audio or the capability.
        listOf("PcmRing", "PcmRing\$Cursor", "RecordingSession", "PcmRing\$EpochGeneration").forEach { n ->
            assertTrue("fieldvoice.core.audio.$n" in names, "walk missed $n: $names")
        }

        val violations = buildList {
            classes.forEach { c ->
                val supers = allSupertypes(c)
                if ("java.io.Serializable" in supers) add("${c.name} implements java.io.Serializable")
                if ("android.os.Parcelable" in supers) add("${c.name} implements android.os.Parcelable")
                if (c.annotations.any { it.annotationClass.java.name.startsWith("kotlinx.serialization.") })
                    add("${c.name} has a kotlinx.serialization annotation")
                if (c.declaredClasses.any { it.simpleName == "\$serializer" })
                    add("${c.name} has a generated kotlinx serializer")
                if (c.declaredMethods.any { it.name == "serializer" } ||
                    c.declaredClasses.any { k -> k.declaredMethods.any { it.name == "serializer" } })
                    add("${c.name} exposes serializer()")
                val holdsSamples = generateSequence(c) { it.superclass }.flatMap { it.declaredFields.asSequence() }
                    .any { it.type.isArray && it.type.componentType!!.isPrimitive }
                val ownToString = runCatching { c.getDeclaredMethod("toString") }.isSuccess
                if (holdsSamples && !ownToString) add("${c.name} holds a sample array but has no own toString")
                if (c.isAnnotationPresent(Metadata::class.java) && c.declaredMethods.any { it.name == "component1" } && holdsSamples)
                    add("${c.name} is a data class holding samples")
            }
        }
        assertTrue(violations.isEmpty(), "Idle-audio structural guarantee broken (ADR-0002):\n  " + violations.joinToString("\n  "))
    }

    @Test fun `the guard itself catches a serialisable holder`() {
        // Self-check so the rule can't silently go blind.
        class Leaky(val samples: ShortArray) : java.io.Serializable
        assertTrue("java.io.Serializable" in allSupertypes(Leaky::class.java))
    }
}
