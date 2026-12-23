package fieldvoice.wakeword.api

import fieldvoice.core.assets.AssetIds
import fieldvoice.core.voice.VoiceCommand
import fieldvoice.core.voice.VoiceGrammar

/**
 * The voice commands as keywords (Rscribe T8.5, X3): one [KeywordRole.COMMAND] keyword per command, listening for
 * each way [VoiceGrammar] says it. Ids are `command.<wire>` (`command.mark_fixed`), `command.etr_<minutes>`, and
 * `asset.<id>` for a register asset ([asset]); [command] reads one back.
 *
 * Thresholds: a job command acts at once (a work order moves, the crew's customers get an ETR), so it is held to
 * the stricter [JOB_THRESHOLD]; take photo and the alerts to the default. Picked by CommandPhraseEvalTest on
 * synthetic voices (evals/wakeword/commands-report.json) and re-picked on M1's recordings.
 */
object VoiceCommandKeywords {
    const val COMMAND = "command"
    const val ASSET = "asset"
    const val JOB_THRESHOLD = 0.3f
    const val THRESHOLD = 0.25f
    /** Assets are many and near-alike ("pole four four one seven" vs "…one eight"): a miss beats the wrong pole. */
    const val ASSET_THRESHOLD = 0.3f

    val FIXED: List<Keyword> = VoiceGrammar.phrases.map { (cmd, said) ->
        Keyword("$COMMAND.${cmd.wire}", KeywordRole.COMMAND, said.first(), threshold = threshold(cmd), sounds = said)
    }

    val ETR: List<Keyword> = VoiceGrammar.ETR_MINUTES.map { m ->
        val said = VoiceGrammar.etrPhrases(m)
        Keyword("$COMMAND.etr_$m", KeywordRole.COMMAND, "ETR ${VoiceGrammar.durationForms(m).first()}", threshold = JOB_THRESHOLD, sounds = said)
    }

    val ALL: List<Keyword> = FIXED + ETR

    /** Register asset [id] of [type] as a keyword ("pole 4417"), or null when it can't be said ([VoiceGrammar.assetPhrases]). */
    fun asset(id: String, type: String?): Keyword? {
        val said = VoiceGrammar.assetPhrases(id, type).ifEmpty { return null }
        val n = AssetIds.normalize(id)
        return Keyword("$ASSET.${n.lowercase()}", KeywordRole.COMMAND, "${VoiceGrammar.assetWord(type)} $n", threshold = ASSET_THRESHOLD, sounds = said)
    }

    /** The command [k] stands for, or null when it isn't one of these. */
    fun command(k: Keyword): VoiceCommand? {
        if (k.role != KeywordRole.COMMAND) return null
        val (ns, name) = k.id.split('.', limit = 2).takeIf { it.size == 2 } ?: return null
        return when (ns) {
            ASSET -> VoiceCommand.Asset(AssetIds.normalize(name)).takeIf { name.isNotEmpty() }
            COMMAND -> name.removePrefix("etr_").takeIf { name.startsWith("etr_") }?.toIntOrNull()?.let { VoiceCommand.Etr(it) }
                ?: VoiceGrammar.phrases.keys.firstOrNull { it.wire == name }
            else -> null
        }
    }

    private fun threshold(c: VoiceCommand) = if (c.endsReport) JOB_THRESHOLD else THRESHOLD
}
