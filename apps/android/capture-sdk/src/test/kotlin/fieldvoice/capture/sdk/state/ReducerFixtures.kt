package fieldvoice.capture.sdk.state

import fieldvoice.core.model.FramePos
import fieldvoice.core.model.IdGenerator
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.ShiftId
import fieldvoice.core.model.session.ClockChangeKind
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.ThermalStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.KeywordRole

/**
 * Named models, an event DSL and canonical effect/state strings for `transitions.csv` (08 §9.1).
 * Times are offsets in ms from [T]. Session ids render as S0/S1/S2: S0 and S1 exist in the fixtures,
 * S2 is the next id the reducer mints.
 */
object ReducerFixtures {
    val T = MonoNanos(100 * MonoNanos.PER_SECOND)
    val S0 = SessionId("01J00000000000000000000000")
    val S1 = SessionId("01J00000000000000000000001")
    val S2 = SessionId("01J00000000000000000000002")
    val SHIFT = ShiftId("01J000000000000000000000SH")
    val NEW_SHIFT = ShiftId("01J000000000000000000001SH")
    const val WRITE_POS = 160_000L

    fun at(ms: Long) = T + ms * MonoNanos.PER_MS

    /** Mints S2 (then S3, …) and [NEW_SHIFT]. */
    class FixedIds : IdGenerator {
        private var n = 2
        override fun session() = SessionId("01J0000000000000000000000" + "0123456789ABCDEFGHJKMNPQRSTVWXYZ"[n++ % 32])
        override fun shift() = NEW_SHIFT
        override fun revision() = RevisionId("01J00000000000000000000REV")
    }

    fun keyword(role: KeywordRole) = Keyword("${role.name.lowercase()}.test", role, role.name.lowercase().replace('_', ' '))

    fun detection(role: KeywordRole, epoch: Int = 0) =
        Detection(keyword(role), score = null, engineId = "sherpa-onnx", modelId = "kws-test", epoch = epoch,
            startFrame = FramePos(150_000), endFrame = FramePos(158_000))

    val params = CaptureParams(vad = true)

    private val shiftCtx = ShiftCtx(SHIFT, T - 3_600_000 * MonoNanos.PER_MS, epoch = 0, audioOn = true)

    private fun rec(phase: RecPhase = RecPhase.Active, routing: Routing = Routing.None) = CaptureState.Recording(
        S1, Trigger.APP_BUTTON, FramePos(WRITE_POS - 16_000), params.effectivePreRollButtonMs, startedAt = T, lastSpeechAt = T,
        maxDurationMs = params.effectiveMaxDurationMs, phase = phase, routing = routing,
    )

    private fun paused(r: PauseReason, resumeAt: MonoNanos? = null) =
        CaptureState.Paused(r, T, resumeAt, autoResume = r !is PauseReason.AudioFault && r !is PauseReason.PermissionMissing)

    /** Named starting models (column `from`). */
    fun model(name: String): CaptureModel {
        val on = CaptureModel(shift = shiftCtx)
        val off = on.copy(shift = shiftCtx.copy(audioOn = false))
        return when (name) {
            "off" -> CaptureModel()
            "starting" -> CaptureModel(CaptureState.Starting(Trigger.APP_BUTTON, T), shift = ShiftCtx(SHIFT, T))
            "idle" -> on.copy(state = CaptureState.Idle(T))
            "idle_refractory" -> on.copy(state = CaptureState.Idle(T, at(1_500)))
            "rec" -> on.copy(state = rec())
            "rec_urgent" -> on.copy(state = rec().copy(urgentHint = true))
            "rec_endcand" -> on.copy(state = rec(RecPhase.EndCandidate(at(10_000), detection(KeywordRole.END))))
            "rec_warned" -> on.copy(state = rec(RecPhase.SilenceWarned(at(8_000))))
            "rec_earbud" -> on.copy(state = rec(routing = Routing.Pending(T)))
            "closing" -> on.copy(state = CaptureState.Closing(rec(), EndReason.END_PHRASE, FramePos(WRITE_POS), at(3_000)))
            // Closed in epoch 0, so a "continue" is judged by where it started (row 43).
            "closing_e0" -> on.copy(state = CaptureState.Closing(rec(), EndReason.END_PHRASE, FramePos(WRITE_POS), at(3_000), endEpoch = 0))
            "finalizing" -> on.copy(state = CaptureState.Finalizing(S0, EndReason.BUTTON, at(1_500)))
            "paused_call" -> on.copy(state = paused(PauseReason.PhoneCall), env = Env(inCall = true))
            // A call that cut S1 (row 37): seal outcome pending, saved, failed (T3.5).
            "paused_call_cut" -> on.copy(state = paused(PauseReason.PhoneCall).copy(cut = CutReport(S1)), env = Env(inCall = true))
            "paused_call_saved" -> on.copy(state = paused(PauseReason.PhoneCall).copy(cut = CutReport(S1, true)), env = Env(inCall = true))
            "paused_call_failed" -> on.copy(state = paused(PauseReason.PhoneCall).copy(cut = CutReport(S1, false)), env = Env(inCall = true))
            "paused_mic_in_use" -> on.copy(state = paused(PauseReason.MicInUseByOtherApp), env = Env(clientSilenced = true, silencedSince = T))
            "paused_mic_blocked" -> on.copy(state = paused(PauseReason.MicBlocked), env = Env(zeroSince = T))
            "paused_user" -> off.copy(state = paused(PauseReason.User(null)))
            "paused_user_timed" -> off.copy(state = paused(PauseReason.User(at(60_000)), at(60_000)))
            "paused_storage" -> off.copy(state = paused(PauseReason.StorageFull), env = Env(freeBytes = 50 * CaptureParams.MB))
            "paused_battery" -> off.copy(state = paused(PauseReason.LowBattery), env = Env(batteryPct = 9))
            "paused_thermal" -> off.copy(state = paused(PauseReason.Thermal), env = Env(thermal = ThermalStatus.CRITICAL))
            "paused_fault" -> off.copy(state = paused(PauseReason.AudioFault(-3)), env = Env(audioErrors = 3))
            "paused_perm" -> off.copy(state = paused(PauseReason.PermissionMissing(Permissions.RECORD_AUDIO)), env = Env(micGranted = false))
            "stopping1" -> on.copy(state = CaptureState.Stopping(StopReason.USER, T, setOf(S1)))
            "stopping2" -> on.copy(state = CaptureState.Stopping(StopReason.USER, T, setOf(S0, S1)))
            else -> error("unknown fixture '$name'")
        }
    }

    /** Space-separated modifiers (column `env`); `earbud`/`novad` change the params instead. */
    fun withEnv(m: CaptureModel, mods: String): Pair<CaptureModel, CaptureParams> {
        var model = m
        var p = params
        for (mod in mods.split(' ').filter { it.isNotBlank() && it != "-" }) {
            val (k, v) = mod.split('=').let { it[0] to it.getOrNull(1) }
            val e = model.env
            model = when (k) {
                "inCall" -> model.copy(env = e.copy(inCall = true))
                "silenced" -> model.copy(env = e.copy(clientSilenced = true, silencedSince = T))
                "silencedBySystem" -> model.copy(env = e.copy(clientSilenced = true, silencedSince = T, silencedBySystem = true))
                "zero" -> model.copy(env = e.copy(zeroSince = T))
                "speaking" -> model.copy(env = e.copy(speaking = true))
                "noMic" -> model.copy(env = e.copy(micGranted = false))
                "noLocation" -> model.copy(env = e.copy(locationGranted = false))
                "free" -> model.copy(env = e.copy(freeBytes = bytes(v!!)))
                "battery" -> model.copy(env = e.copy(batteryPct = v!!.toInt()))
                "charging" -> model.copy(env = e.copy(charging = true))
                "thermal" -> model.copy(env = e.copy(thermal = ThermalStatus.valueOf(v!!)))
                "offline" -> model.copy(env = e.copy(online = false))
                "audioErrors" -> model.copy(env = e.copy(audioErrors = v!!.toInt()))
                "hoursEnded" -> model.copy(shift = model.shift!!.copy(hoursEnded = true))
                "earbud" -> model.also { p = p.copy(recordViaEarbud = true) }
                "novad" -> model.also { p = p.copy(vad = false) }
                "urgentByDefault" -> model.also { p = p.copy(urgentByDefault = true) }
                else -> error("unknown env modifier '$mod'")
            }
        }
        return model to p
    }

    private fun bytes(s: String) = if (s.endsWith("MB")) s.removeSuffix("MB").toLong() * CaptureParams.MB else s.toLong()

    private fun session(s: String) = when (s) { "S0" -> S0; "S1" -> S1; "S2" -> S2; else -> error("session $s") }

    private val CALL = Regex("""^(\w+)(?:\(([^)]*)\))?(?:@\+(\d+))?$""")

    /** `Name(args)@+ms` (column `event`); `@+ms` defaults to 1000. */
    fun event(spec: String): CaptureEvent {
        val g = CALL.matchEntire(spec.trim()) ?: error("bad event '$spec'")
        val name = g.groupValues[1]
        val args = g.groupValues[2].split(' ').filter { it.isNotBlank() }
        val ms = g.groupValues[3].ifEmpty { "1000" }.toLong()
        val t = at(ms)
        val pos = FramePos(WRITE_POS + ms * 16)
        fun trigger(i: Int = 0) = Trigger.entries.first { it.name.lowercase() == (args.getOrNull(i) ?: "app_button") }
        return when (name) {
            "StartShift" -> CaptureEvent.StartShift(t, trigger(), fromVisibleUi = "visible" in args)
            "StopShift" -> CaptureEvent.StopShift(t, trigger())
            "RecordNow" -> CaptureEvent.RecordNow(t, trigger(), pos, urgent = "urgent" in args)
            "StopRecording" -> CaptureEvent.StopRecording(t, trigger(), pos)
            "Discard" -> CaptureEvent.Discard(t, trigger())
            "Pause" -> CaptureEvent.Pause(t, args.firstOrNull()?.let { t + it.toLong() * MonoNanos.PER_MS })
            "Resume" -> CaptureEvent.Resume(t, trigger())
            "MarkUrgent" -> CaptureEvent.MarkUrgent(t)
            "ServiceStarted" -> CaptureEvent.ServiceStarted(t, mic = true, location = true)
            "ServiceStartFailed" -> CaptureEvent.ServiceStartFailed(t, "not allowed")
            "AudioStarted" -> CaptureEvent.AudioStarted(t, args.single().toInt())
            "AudioFailed" -> CaptureEvent.AudioFailed(t, args.single().toInt(), "dead")
            "AudioReadError" -> CaptureEvent.AudioReadError(t, args.single().toInt())
            "SessionOpenFailed" -> CaptureEvent.SessionOpenFailed(t, session(args.single()), "disk")
            // KW(ROLE) or KW(ROLE start=frame): the phrase started at that frame (and ended 8 000 frames later).
            "KW" -> {
                val start = args.getOrNull(1)?.removePrefix("start=")?.toLong()
                val d = detection(KeywordRole.valueOf(args.first()))
                CaptureEvent.KeywordDetected(t, if (start == null) d else d.copy(startFrame = FramePos(start), endFrame = FramePos(start + 8_000)), pos)
            }
            // VadStart / VadEnd at the event's write position, or at the frame given.
            "VadStart" -> CaptureEvent.VadSpeechStart(t, args.firstOrNull()?.let { FramePos(it.toLong()) } ?: pos)
            "VadEnd" -> CaptureEvent.VadSpeechEnd(t, args.firstOrNull()?.let { FramePos(it.toLong()) } ?: pos)
            "Tick" -> CaptureEvent.Tick(t, pos)
            // RouteChanged(to) from the built-in mic, or RouteChanged(from to).
            "RouteChanged" -> if (args.size == 2) CaptureEvent.RouteChanged(t, args[0], args[1]) else CaptureEvent.RouteChanged(t, "builtin", args.single())
            "RouteReady" -> CaptureEvent.RouteReady(t, args.single())
            "RouteFailed" -> CaptureEvent.RouteFailed(t, "sco_timeout")
            // Silenced(true) by another app, Silenced(true system) by the mic toggle.
            "Silenced" -> CaptureEvent.ClientSilenced(t, args[0].toBooleanStrict(), otherApp = "system" !in args)
            "ZeroRun" -> CaptureEvent.ZeroRun(t, args.single().toLong(), ended = false)
            "ZeroRunEnd" -> CaptureEvent.ZeroRun(t, 4_000, ended = true)
            "Call" -> CaptureEvent.CallState(t, args.single().toBooleanStrict())
            "FinalizeDone" -> CaptureEvent.FinalizeDone(t, session(args[0]), ok = args[1] == "ok", error = if (args[1] == "ok") null else "io")
            "Storage" -> CaptureEvent.Storage(t, bytes(args.single()))
            "Battery" -> CaptureEvent.Battery(t, args[0].toInt(), charging = "charging" in args)
            "Thermal" -> CaptureEvent.ThermalChanged(t, ThermalStatus.valueOf(args.single()))
            "Clock" -> CaptureEvent.ClockChanged(t, ClockChangeKind.valueOf(args.single()))
            "Net" -> CaptureEvent.Connectivity(t, online = args.single() == "online", airplane = false)
            "Perm" -> CaptureEvent.PermissionChanged(
                t,
                when (args[0]) { "mic" -> Permissions.RECORD_AUDIO; "fine" -> Permissions.FINE_LOCATION; else -> Permissions.COARSE_LOCATION },
                args[1].toBooleanStrict(),
            )
            "ShiftHoursEnded" -> CaptureEvent.ShiftHoursEnded(t)
            "NotifDismissed" -> CaptureEvent.NotificationDismissed(t)
            "Tts" -> CaptureEvent.TtsState(t, args.single().toBooleanStrict())
            else -> error("unknown event '$name'")
        }
    }

    // ---- canonical strings ------------------------------------------------------------------------

    private fun id(s: SessionId) = when (s) { S0 -> "S0"; S1 -> "S1"; S2 -> "S2"; else -> s.value }
    private fun ms(t: MonoNanos) = "@+${(t - T) / MonoNanos.PER_MS}"
    private fun Enum<*>.low() = name.lowercase()

    fun render(s: CaptureState): String = when (s) {
        CaptureState.Off -> "Off"
        is CaptureState.Starting -> "Starting"
        is CaptureState.Idle -> if (s.refractoryUntil == null) "Idle" else "Idle(refractory${ms(s.refractoryUntil)})"
        is CaptureState.Recording -> "Recording(" + listOfNotNull(
            id(s.session),
            when (s.phase) { RecPhase.Active -> "active"; is RecPhase.SilenceWarned -> "silence_warned"; is RecPhase.EndCandidate -> "end_candidate" },
            if (s.capWarned) "capWarned" else null,
            if (s.urgentHint) "urgent" else null,
            when (s.routing) { Routing.None -> null; is Routing.Pending -> "routing=pending"; is Routing.Ready -> "routing=ready"; Routing.Failed -> "routing=failed" },
        ).joinToString(" ") + ")"
        is CaptureState.Closing -> "Closing(${id(s.rec.session)} ${s.reason.low()} until${ms(s.continueUntil)})"
        is CaptureState.Finalizing -> "Finalizing(${id(s.session)} ${s.reason.low()})"
        is CaptureState.Paused -> "Paused(${s.reason.wire}" + (s.resumeAt?.let { " resume${ms(it)}" } ?: "") +
            (s.cut?.let { " cut=${id(it.session)}" + when (it.saved) { true -> ":saved"; false -> ":failed"; null -> "" } } ?: "") + ")"
        is CaptureState.Stopping -> "Stopping(${s.reason.wire} ${s.pendingSeals.map(::id).sorted().joinToString("+")})"
    }

    /** null: not listed in the table (`state` logs and snapshots are checked by the property tests). */
    fun render(e: Effect): String? = when (e) {
        is Effect.OpenShift -> "OpenShift"
        is Effect.CloseShift -> "CloseShift"
        is Effect.StartForeground -> "StartForeground(" + listOfNotNull("mic".takeIf { e.mic }, "location".takeIf { e.location }).joinToString(" ") + ")"
        Effect.StopForeground -> "StopForeground"
        is Effect.StartAudio -> "StartAudio(${e.reason.low()})"
        Effect.StopAudio -> "StopAudio"
        is Effect.KeywordSet -> "KeywordSet(${e.set.low()})"
        is Effect.Sensing -> "Sensing(${e.mode.low()})"
        is Effect.OpenSession -> "OpenSession(${id(e.id)} ${e.trigger.low()} frame=${e.startFrame.value} preroll=${e.preRollMs} epoch=${e.epoch ?: "new"}${if (e.urgentHint) " urgent" else ""})"
        is Effect.CloseSession -> "CloseSession(${id(e.id)} ${e.reason.low()} end=${e.endFrame?.value ?: "head"}${if (e.phrase != null) " phrase" else ""})"
        is Effect.ReopenSession -> "ReopenSession(${id(e.id)} at=${e.atFrame.value})"
        is Effect.Seal -> "Seal(${id(e.id)} ${e.reason.low()})"
        is Effect.Trash -> "Trash(${id(e.id)})"
        is Effect.Log -> when (val b = e.body) {
            is EventBody.State -> null
            is EventBody.Button -> "Log(button:${b.action.low()})"
            is EventBody.Wake -> "Log(wake" + (b.ignored?.let { ":" + it.low() } ?: "") + ")"
            is EventBody.Error -> "Log(error:${b.code})"
            is EventBody.Cancel -> "Log(cancel:${b.via.low()})"
            is EventBody.UrgentHint -> "Log(urgent_hint:${b.via.low()})"
            is EventBody.Vad -> "Log(vad:${b.speech})"
            else -> "Log(${b.wireType})"
        }
        is Effect.ForceClockAnchor -> "ForceClockAnchor(${e.reason.low()})"
        is Effect.Earcon -> "Earcon(${e.kind})"
        is Effect.Speak -> "Speak(${e.key}${if (e.verboseOnly) " verbose" else ""})"
        is Effect.Haptic -> "Haptic(${e.pattern})"
        is Effect.Notify -> "Notify(${e.kind})"
        is Effect.Alert -> if (e.cancel) "AlertCancel(${e.kind})" else "Alert(${e.kind})"
        is Effect.VoiceCommand -> "VoiceCommand(${e.command.wire})"
        is Effect.RouteMic -> "RouteMic(${if (e.toEarbud) "earbud" else "builtin"})"
        Effect.ClearRoute -> "ClearRoute"
        is Effect.WakeLock -> if (e.hold) "WakeLock(on ${e.timeoutMs})" else "WakeLock(off)"
        is Effect.KickUpload -> "KickUpload(" + listOfNotNull(e.id?.let(::id) ?: "all", "urgent".takeIf { e.urgent }).joinToString(" ") + ")"
        is Effect.PersistSnapshot -> null
        Effect.StopSelf -> "StopSelf"
    }
}
