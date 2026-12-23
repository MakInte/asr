package fieldvoice.wakeword.api

import fieldvoice.core.assets.AssetIds
import fieldvoice.core.voice.VoiceCommand
import fieldvoice.core.voice.VoiceGrammar

/**
 * The voice commands as keywords (Rscribe T8.5, X3): one [KeywordRole.COMMAND] keyword per command, listening for
 * each way [VoiceGrammar] says it. Ids are `command.<wire>` (`command.mark_fixed`), `command.etr_<minutes>`, and
 * `asset.<id>` for a register asset ([asset]); [command] reads one back.
 *
 * Thresholds and boosts per group (job commands, alerts, take photo, assets) are CommandPhraseEvalTest's picks on
 * synthetic voices (evals/wakeword/commands-report.json); re-pick them on M1's recordings.
 */
object VoiceCommandKeywords {
    const val COMMAND = "command"
    const val ASSET = "asset"
    const val JOB_THRESHOLD = 0.15f
    const val THRESHOLD = 0.3f
    /** Assets are many and near-alike ("pole four four one seven" vs "…one eight"); the pick fires no wrong pole among five. */
    const val ASSET_THRESHOLD = 0.15f
    const val JOB_BOOST = 1.5f
    const val ALERT_THRESHOLD = 0.15f
    const val ALERT_BOOST = 2.0f
    const val BOOST = 1.5f
    const val ASSET_BOOST = 1.5f

    val FIXED: List<Keyword> = VoiceGrammar.phrases.map { (cmd, said) ->
        Keyword("$COMMAND.${cmd.wire}", KeywordRole.COMMAND, said.first(), threshold = threshold(cmd), boost = boost(cmd), sounds = said)
    }

    val ETR: List<Keyword> = VoiceGrammar.ETR_MINUTES.map { m ->
        val said = VoiceGrammar.etrPhrases(m)
        Keyword("$COMMAND.etr_$m", KeywordRole.COMMAND, "ETR ${VoiceGrammar.durationForms(m).first()}", threshold = JOB_THRESHOLD, boost = JOB_BOOST, sounds = said)
    }

    val ALL: List<Keyword> = FIXED + ETR

    /** Register asset [id] of [type] as a keyword ("pole 4417"), or null when it can't be said ([VoiceGrammar.assetPhrases]). */
    fun asset(id: String, type: String?): Keyword? {
        val said = VoiceGrammar.assetPhrases(id, type).ifEmpty { return null }
        val n = AssetIds.normalize(id)
        return Keyword("$ASSET.${n.lowercase()}", KeywordRole.COMMAND, "${VoiceGrammar.assetWord(type)} $n", threshold = ASSET_THRESHOLD, boost = ASSET_BOOST, sounds = said)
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

    private fun threshold(c: VoiceCommand) = when {
        c.endsReport -> JOB_THRESHOLD
        c is VoiceCommand.Alert -> ALERT_THRESHOLD
        else -> THRESHOLD
    }

    private fun boost(c: VoiceCommand) = when {
        c.endsReport -> JOB_BOOST
        c is VoiceCommand.Alert -> ALERT_BOOST
        else -> BOOST
    }
}
