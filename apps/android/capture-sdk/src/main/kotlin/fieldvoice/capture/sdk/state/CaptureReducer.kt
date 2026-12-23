package fieldvoice.capture.sdk.state

import fieldvoice.core.model.FramePos
import fieldvoice.core.model.IdGenerator
import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.ButtonAction
import fieldvoice.core.model.session.ButtonSource
import fieldvoice.core.model.session.CancelVia
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.ThermalStatus
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.model.session.UrgentVia
import fieldvoice.core.model.session.WakeIgnored
import fieldvoice.wakeword.api.Detection
import fieldvoice.wakeword.api.KeywordRole
import fieldvoice.wakeword.api.VoiceCommandKeywords
import fieldvoice.core.model.session.CommandContext

/**
 * The pure capture reducer, `(CaptureModel, CaptureEvent) → (CaptureModel, Effects)` (08 §2.3).
 * No clocks, timers or I/O: time arrives as `event.at` and the 250 ms `Tick` drives every timeout.
 * Ids come from [ids]. Each row of the 08 §2.4 table is one branch here and one line of
 * `transitions.csv` in the tests; deviations are noted there.
 *
 * Applied to every transition, after the state rules ([finish]):
 * - no `Earcon`/`Speak` while in a call (row 11, invariant 4);
 * - each earcon left without its own haptic gets its 04 §1.2 twin ([HapticPattern.twinOf]);
 * - `ShiftCtx.audioOn` follows the last StartAudio/StopAudio;
 * - a change of state class adds `Log(state)` (before `CloseShift`, so it reaches the shift log) and
 *   `PersistSnapshot`.
 */
class CaptureReducer(private val cfg: CaptureParams, private val ids: IdGenerator) {

    private val maxMs = cfg.effectiveMaxDurationMs

    fun reduce(m: CaptureModel, e: CaptureEvent): Transition {
        var mm = m.copy(env = m.env.apply(e))
        if (e is CaptureEvent.AudioStarted) mm.shift?.let { mm = mm.copy(shift = it.copy(epoch = e.epoch, audioOn = true)) }
        if (e is CaptureEvent.AudioFailed) mm.shift?.let { mm = mm.copy(shift = it.copy(audioOn = false)) }
        if (e is CaptureEvent.ShiftHoursEnded) mm.shift?.let { mm = mm.copy(shift = it.copy(hoursEnded = true)) }
        return finish(m, e, global(mm, e) ?: byState(mm, e))
    }

    // ---- global rules (any state) -----------------------------------------------------------------

    private fun global(m: CaptureModel, e: CaptureEvent): Transition? = when (e) {
        is CaptureEvent.ClockChanged ->                                                      // row 61
            m.stay(Effect.Log(EventBody.ClockChange(e.kind)), Effect.ForceClockAnchor(AnchorReason.CLOCK_CHANGE))
        is CaptureEvent.Connectivity ->                                                      // row 62
            m.stay(*listOfNotNull(
                Effect.Log(EventBody.Network(e.online, airplane = e.airplane)),
                if (e.online) Effect.KickUpload(null, urgent = false) else null,
            ).toTypedArray())
        is CaptureEvent.NotificationDismissed -> if (m.state == CaptureState.Off) m.stay() else m.stay(Effect.Notify(NotifyKind.COMPACT)) // row 60
        is CaptureEvent.StopShift -> stopShift(m, StopReason.USER, e.at)                    // row 50
        is CaptureEvent.FinalizeDone ->
            if (m.state is CaptureState.Finalizing || m.state is CaptureState.Stopping) null
            else if (m.state == CaptureState.Off) m.stay()                                    // a seal that outlived the shift
            else {
                // A report a call (or a pause) sealed: remember how it went, to say after the call.
                val s = m.state
                val mm = if (s is CaptureState.Paused && s.cut?.session == e.session) m.copy(state = s.copy(cut = s.cut.copy(saved = e.ok))) else m
                mm.stay(*finalizeFeedback(mm, e, deferred = m.state is CaptureState.Recording || m.state is CaptureState.Closing).toTypedArray())
            }
        is CaptureEvent.PermissionChanged -> when {
            !m.isActive() || e.granted -> null
            e.perm == Permissions.RECORD_AUDIO ->                                             // row 63
                stopShift(m, StopReason.PERMISSION_LOST, e.at).let { it.copy(effects = it.effects + Effect.Alert(AlertKind.PERMISSION_LOST)) }
            e.perm == Permissions.FINE_LOCATION || e.perm == Permissions.COARSE_LOCATION ->  // row 64
                if (m.env.locationGranted) null
                else m.stay(Effect.Sensing(SensingMode.OFF), Effect.Log(EventBody.Error("location_revoked")), Effect.Alert(AlertKind.PERMISSION_LOST))
            else -> null
        }
        else -> null
    }

    private fun CaptureModel.isActive() = state != CaptureState.Off && state !is CaptureState.Stopping

    private fun byState(m: CaptureModel, e: CaptureEvent): Transition = when (val s = m.state) {
        CaptureState.Off -> off(m, e)
        is CaptureState.Starting -> starting(m, s, e)
        is CaptureState.Idle -> idle(m, s, e)
        is CaptureState.Recording -> recording(m, s, e)
        is CaptureState.Closing -> closing(m, s, e)
        is CaptureState.Finalizing -> finalizing(m, s, e)
        is CaptureState.Paused -> paused(m, s, e)
        is CaptureState.Stopping -> stopping(m, s, e)
    }

    // ---- Off ----------------------------------------------------------------------------------------

    private fun off(m: CaptureModel, e: CaptureEvent): Transition = when (e) {
        is CaptureEvent.StartShift ->
            if ((e.fromVisibleUi || e.source == Trigger.NOTIFICATION || e.source == Trigger.WIDGET) &&
                m.env.micGranted && m.env.freeBytes >= cfg.minFreeToStartBytes
            ) {                                                                                       // row 1
                val shift = ids.shift()
                Transition(
                    m.copy(state = CaptureState.Starting(e.source, e.at), shift = ShiftCtx(shift, e.at)),
                    listOf(
                        Effect.OpenShift(shift),
                        Effect.StartForeground(mic = true, location = m.env.locationGranted),
                        Effect.Notify(NotifyKind.STARTING),
                    ),
                )
            } else m.stay(Effect.Alert(AlertKind.START_FAILED), Effect.StopSelf)                      // row 2
        // A notification action that arrives after the shift ended: nothing to do but stop the service.
        is CaptureEvent.RecordNow, is CaptureEvent.StopRecording, is CaptureEvent.Discard,
        is CaptureEvent.Pause, is CaptureEvent.Resume, is CaptureEvent.MarkUrgent -> m.stay(Effect.StopSelf)
        else -> m.stay()
    }

    // ---- Starting -----------------------------------------------------------------------------------

    private fun starting(m: CaptureModel, s: CaptureState.Starting, e: CaptureEvent): Transition = when {
        e is CaptureEvent.ServiceStarted ->                                                           // row 3
            m.stay(Effect.StartAudio(EpochReason.SHIFT_START), Effect.Sensing(SensingMode.IDLE))
        e is CaptureEvent.AudioStarted -> Transition(                                                 // row 4
            m.copy(state = CaptureState.Idle(e.at)),
            listOf(
                Effect.KeywordSet(KeywordSetName.IDLE), Effect.Earcon(EarconKind.ARMED),
                Effect.Speak("listening_on", verboseOnly = true), Effect.Notify(NotifyKind.LISTENING),
                Effect.ForceClockAnchor(AnchorReason.STATE),
            ),
        ).then { if (it.env.inCall) pauseFor(it, PauseReason.PhoneCall, e.at) else it.stay() }    // a shift started during a call
        e is CaptureEvent.ServiceStartFailed -> startFailed(m, "service_start_failed", e.error)    // row 5
        e is CaptureEvent.AudioFailed -> startFailed(m, "audio_start_failed", "code=${e.code} ${e.detail}")
        e is CaptureEvent.Tick && (e.at - s.since) / MonoNanos.PER_MS > cfg.startingTimeoutMs ->     // row 6
            startFailed(m, "start_timeout", null)
        e is CaptureEvent.ShiftHoursEnded -> stopShift(m, StopReason.SHIFT_HOURS, e.at)
        else -> m.stay()
    }

    private fun startFailed(m: CaptureModel, code: String, detail: String?): Transition = Transition(
        m.copy(state = CaptureState.Off, shift = null),
        listOfNotNull(
            Effect.Log(EventBody.Error(code, detail?.take(500))),
            Effect.Alert(AlertKind.START_FAILED),
            Effect.StopAudio,
            Effect.Sensing(SensingMode.OFF),
            m.shift?.let { Effect.CloseShift(it.id) },
            Effect.StopForeground,
            Effect.StopSelf,
        ),
    )

    // ---- Idle ---------------------------------------------------------------------------------------

    private fun idle(m: CaptureModel, s: CaptureState.Idle, e: CaptureEvent): Transition = when {
        e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.START -> when {
            s.refractoryUntil != null && e.at < s.refractoryUntil ->                                  // row 7
                m.stay(Effect.Log(wake(e.det, WakeIgnored.REFRACTORY)))
            else -> blockReason(m.env)?.let { blocked(m, it, e.at, wake(e.det, WakeIgnored.BLOCKED)) } // row 8
                ?: startRecording(m, Trigger.WAKE_WORD, e.det.startFrame, cfg.effectivePreRollWakeMs, e.at, Effect.Log(wake(e.det, null)))
        }
        e is CaptureEvent.RecordNow -> blockReason(m.env)?.let { blocked(m, it, e.at, null) }         // row 10
            ?: startRecording(m, e.source, e.writePos, cfg.effectivePreRollButtonMs, e.at, button(e.source, pressed(e)), hazard(e))
        e is CaptureEvent.CallState && e.inCall -> pauseFor(m, PauseReason.PhoneCall, e.at)          // row 11
        e is CaptureEvent.ClientSilenced && e.silenced && !m.env.inCall ->                            // row 12
            pauseFor(m, silencedReason(m.env), e.at)
        e is CaptureEvent.ZeroRun && !e.ended && e.ms >= cfg.zeroRunBlockedMs && !m.env.inCall && !m.env.clientSilenced ->
            pauseFor(m, PauseReason.MicBlocked, e.at)                                                 // row 13
        e is CaptureEvent.Pause -> userPause(m, e)                                                    // row 14
        e is CaptureEvent.Storage && e.freeBytes < cfg.minFreeToRecordBytes -> pauseFor(m, PauseReason.StorageFull, e.at) // row 15
        e is CaptureEvent.Battery && e.pct <= cfg.lowBatteryPausePct && !e.charging && cfg.pauseOnLowBattery ->
            pauseFor(m, PauseReason.LowBattery, e.at)                                                 // row 16
        e is CaptureEvent.ThermalChanged && e.status >= ThermalStatus.CRITICAL -> pauseFor(m, PauseReason.Thermal, e.at) // row 17
        e is CaptureEvent.AudioReadError ->
            if (m.env.audioErrors < 3) m.stay(Effect.StopAudio, Effect.StartAudio(EpochReason.READ_ERROR))     // row 18
            else pauseFor(m, PauseReason.AudioFault(e.code), e.at)                                    // row 19
        e is CaptureEvent.AudioFailed -> pauseFor(m, PauseReason.AudioFault(e.code), e.at)
        e is CaptureEvent.ShiftHoursEnded -> stopShift(m, StopReason.SHIFT_HOURS, e.at)              // row 20
        else -> m.stay()
    }

    /** A wake or a press while recording isn't possible: pause for [reason], audibly (row 8). */
    private fun blocked(m: CaptureModel, reason: PauseReason, at: MonoNanos, log: EventBody?): Transition {
        val pause = pauseFor(m, reason, at)
        val speak = if (pause.effects.any { it is Effect.Speak }) null else Effect.Speak(speakKey(reason))
        return Transition(pause.model, listOfNotNull(log?.let { Effect.Log(it) }, Effect.Earcon(EarconKind.ERROR), speak) + pause.effects)
    }

    /** The Hazard button's press is logged as `urgent`, a plain one as `record`. */
    private fun pressed(e: CaptureEvent.RecordNow) = if (e.urgent) ButtonAction.URGENT else ButtonAction.RECORD

    private fun hazard(e: CaptureEvent.RecordNow) = if (e.urgent) UrgentVia.BUTTON else null

    /**
     * [urgent]: why the Session starts with the urgent hint (T3.6): the Hazard button, else the tool's
     * report type if it is urgent by default. Then `open.json` says so and the upload starts at once, so the
     * server's placeholder (09 §4.7) appears while the worker is still talking.
     */
    private fun startRecording(
        m: CaptureModel, trigger: Trigger, start: FramePos, preRollMs: Int, at: MonoNanos, log: Effect.Log?,
        urgent: UrgentVia? = null,
    ): Transition {
        val shift = checkNotNull(m.shift) { "recording without a shift" }
        val id = ids.session()
        val via = urgent ?: UrgentVia.REPORT_TYPE.takeIf { cfg.urgentByDefault }
        val rec = CaptureState.Recording(
            id, trigger, start, preRollMs, at, lastSpeechAt = at, maxDurationMs = maxMs,
            routing = if (cfg.recordViaEarbud) Routing.Pending(at) else Routing.None,
            urgentHint = via != null,
        )
        // A press while the recorder is off (a pause that stopped it, row 58): restart it first and
        // start at the new epoch's head; pre-roll from the old epoch is gone.
        val audioOff = !shift.audioOn
        return Transition(
            m.copy(state = rec),
            listOfNotNull(
                if (audioOff) Effect.StartAudio(EpochReason.RESUME) else null,
                Effect.WakeLock(true, maxMs + CaptureParams.WAKE_LOCK_SLACK_MS),
                Effect.OpenSession(id, shift.id, trigger, if (audioOff) null else shift.epoch, start, preRollMs, at, urgentHint = via != null),
                log,
                via?.let { Effect.Log(EventBody.UrgentHint(it)) },
                Effect.KeywordSet(KeywordSetName.RECORDING),
                Effect.Sensing(SensingMode.RECORDING),
                if (cfg.recordViaEarbud) Effect.RouteMic(true) else Effect.Earcon(EarconKind.WAKE),
                Effect.Haptic(HapticPattern.ONE_FIRM),
                via?.let { Effect.Speak("urgent_marked", verboseOnly = true) },
                Effect.Notify(NotifyKind.RECORDING),
                via?.let { Effect.KickUpload(id, urgent = true) },
            ),
        )
    }

    // ---- Recording ----------------------------------------------------------------------------------

    private fun recording(m: CaptureModel, s: CaptureState.Recording, e: CaptureEvent): Transition = when (e) {
        is CaptureEvent.Tick -> recordingTick(m, s, e)
        is CaptureEvent.VadSpeechStart -> {                                                           // rows 21, 22
            val p = s.phase
            m.with(
                s.copy(lastSpeechAt = e.at, phase = RecPhase.Active),
                *listOfNotNull(
                    if (p is RecPhase.EndCandidate) Effect.Log(endRejected(p.det)) else null,
                    Effect.Log(EventBody.Vad(true, epochOf(m), e.frame.value)),
                ).toTypedArray(),
            )
        }
        is CaptureEvent.VadSpeechEnd -> {                                                             // rows 21, 22
            val p = s.phase
            val vad = Effect.Log(EventBody.Vad(false, epochOf(m), e.frame.value))
            if (p is RecPhase.EndCandidate && ranOn(m, p.det, e.frame))
                m.with(s.copy(lastSpeechAt = e.at, phase = RecPhase.Active), Effect.Log(endRejected(p.det)), vad)
            else m.with(s.copy(lastSpeechAt = e.at), vad)
        }
        is CaptureEvent.KeywordDetected -> when (e.det.keyword.role) {
            KeywordRole.END -> m.with(s.copy(phase = RecPhase.EndCandidate(e.at, e.det)), Effect.Log(endCandidate(e.det))) // row 23
            KeywordRole.CANCEL -> cancel(m, s.session, e.at, CancelVia.PHRASE, e.det.keyword.id, closed = false)       // row 31
            KeywordRole.URGENT_HINT -> urgent(m, s, EventBody.UrgentHint(UrgentVia.KEYWORD, e.det.keyword.id))        // row 32
            KeywordRole.COMMAND -> command(m, s, e)                                                                  // T8.5
            else -> m.stay()
        }
        is CaptureEvent.StopRecording ->                                                              // row 30
            Transition(m, listOfNotNull(button(e.source, ButtonAction.STOP))).then { finalize(it, s, EndReason.BUTTON, e.writePos, e.at) }
        is CaptureEvent.Discard -> cancel(m, s.session, e.at, cancelVia(e.source), null, closed = false)              // row 31
        is CaptureEvent.MarkUrgent -> urgent(m, s, EventBody.UrgentHint(UrgentVia.BUTTON))                           // row 32
        is CaptureEvent.RecordNow -> if (e.urgent) urgent(m, s, EventBody.UrgentHint(UrgentVia.BUTTON)) else m.stay() // T3.6: Hazard while recording
        is CaptureEvent.RouteReady -> if (s.routing !is Routing.Pending) m.stay() else                                // row 33
            m.with(s.copy(routing = Routing.Ready(e.route)), Effect.Earcon(EarconKind.WAKE))
        is CaptureEvent.RouteFailed -> if (s.routing !is Routing.Pending) m.stay() else                               // row 34
            m.with(s.copy(routing = Routing.Failed), Effect.Earcon(EarconKind.WAKE),
                Effect.Speak("route_failed_phone_mic", verboseOnly = true), Effect.Log(EventBody.Error("route_failed", e.reason.take(500))))
        is CaptureEvent.CallState ->                                                                  // row 37
            if (e.inCall) finalizeThenPause(m, s, EndReason.PHONE_CALL, PauseReason.PhoneCall, e.at) else m.stay()
        is CaptureEvent.Pause -> finalizeThenPause(m, s, EndReason.PAUSE, PauseReason.User(e.resumeAt), e.at, e)     // row 38
        is CaptureEvent.Storage ->                                                                    // row 39
            if (e.freeBytes < cfg.criticalFreeBytes) finalizeThenPause(m, s, EndReason.STORAGE, PauseReason.StorageFull, e.at) else m.stay()
        is CaptureEvent.Battery ->                                                                    // row 40
            if (e.pct <= cfg.criticalBatteryPct && !e.charging) finalizeThenPause(m, s, EndReason.BATTERY, PauseReason.LowBattery, e.at)
            else m.stay()
        is CaptureEvent.ThermalChanged ->                                                             // E17
            if (e.status >= ThermalStatus.EMERGENCY) finalizeThenPause(m, s, EndReason.THERMAL, PauseReason.Thermal, e.at)
            else m.stay(Effect.Log(EventBody.Thermal(e.status)))
        is CaptureEvent.AudioReadError -> m.stay(Effect.StopAudio, Effect.StartAudio(EpochReason.READ_ERROR))       // row 41
        is CaptureEvent.AudioFailed -> finalizeThenPause(m, s, EndReason.MIC_LOST, PauseReason.AudioFault(e.code), e.at)
        // E3a: the earbud or headset mic went away; the runner goes on in a new epoch on the phone's mic.
        is CaptureEvent.RouteChanged -> if (e.from in EXTERNAL_MICS && e.to !in EXTERNAL_MICS)
            m.stay(Effect.Speak("earbud_lost", verboseOnly = true, privateOnly = true), Effect.Haptic(HapticPattern.TWO)) else m.stay()
        // T7.7: framing a photo is quiet. The silence clock holds while the camera is open and starts again
        // from when it closes; a knock already given is taken back.
        is CaptureEvent.CameraOpened -> if (s.phase is RecPhase.SilenceWarned) m.with(s.copy(phase = RecPhase.Active)) else m.stay()
        is CaptureEvent.CameraClosed ->
            m.with(s.copy(lastSpeechAt = e.at, phase = if (s.phase is RecPhase.SilenceWarned) RecPhase.Active else s.phase))
        is CaptureEvent.SessionOpenFailed -> if (e.session != s.session) m.stay() else
            Transition(m, listOf(Effect.Log(EventBody.Error("session_open_failed", e.detail.take(500)))))
                .then { finalize(it, s, EndReason.MIC_LOST, null, e.at) }
        // rows 35, 36: the runner already logs route changes and gaps from the audio signals; row 29 acts on long gaps.
        // row 42: never cut a report at shift end; ShiftCtx.hoursEnded stops the shift on the way back to Idle.
        else -> m.stay()
    }

    private fun recordingTick(m: CaptureModel, s: CaptureState.Recording, e: CaptureEvent.Tick): Transition {
        val now = e.at
        val durMs = (now - s.startedAt) / MonoNanos.PER_MS
        if (durMs >= s.maxDurationMs) return finalize(m, s, EndReason.MAX_DURATION, e.writePos, now)    // row 28
        m.env.silencedSince?.let {                                                                       // row 29
            if ((now - it) / MonoNanos.PER_MS >= cfg.micLostGraceMs)
                return finalizeThenPause(m, s, EndReason.MIC_LOST, silencedReason(m.env), now, micLost = durMs)
        }
        m.env.zeroSince?.let {
            if ((now - it) / MonoNanos.PER_MS >= cfg.micLostGraceMs && !m.env.inCall)
                return finalizeThenPause(m, s, EndReason.MIC_LOST, PauseReason.MicBlocked, now, micLost = durMs)
        }
        val camera = m.env.cameraSince?.let { (now - it) / MonoNanos.PER_MS < cfg.cameraHoldMaxMs } == true
        val quietMs = if (m.env.speaking || camera) 0 else (now - s.lastSpeechAt) / MonoNanos.PER_MS
        when (val p = s.phase) {
            is RecPhase.EndCandidate ->                                                                  // row 24
                if (!m.env.speaking && (now - p.detectedAt) / MonoNanos.PER_MS >= cfg.endConfirmSilenceMs)
                    return close(m, s, EndReason.END_PHRASE, e.writePos, now, p.det)
            is RecPhase.SilenceWarned ->                                                                 // row 26
                if (cfg.vad && quietMs > 0 && (now - p.at) / MonoNanos.PER_MS >= cfg.silenceStopAfterWarnMs)
                    return close(m, s, EndReason.SILENCE_TIMEOUT, e.writePos, now, null)
            RecPhase.Active ->                                                                           // row 25
                if (cfg.vad && quietMs >= cfg.silenceWarnMs)
                    return m.with(s.copy(phase = RecPhase.SilenceWarned(now)), Effect.Earcon(EarconKind.KNOCK),
                        Effect.Haptic(HapticPattern.TWO), Effect.Speak("still_recording", verboseOnly = true))
        }
        if (!s.capWarned && durMs >= s.maxDurationMs - cfg.capWarnBeforeMs)                              // row 27
            return m.with(s.copy(capWarned = true), Effect.Earcon(EarconKind.CAP_WARN))
        return m.stay()
    }

    /**
     * Row 21: the speech that held the end phrase went on past it by more than `endRunOnMs` (the VAD's
     * speech end is in frames, exact), so the phrase was mid-sentence. Frames from another epoch can't
     * be compared: then only a new speech start rejects it.
     */
    private fun ranOn(m: CaptureModel, det: Detection, speechEnd: FramePos): Boolean =
        det.epoch == epochOf(m) && speechEnd.value - det.endFrame.value > cfg.endRunOnMs * CaptureParams.FRAMES_PER_MS

    private fun urgent(m: CaptureModel, s: CaptureState.Recording, body: EventBody.UrgentHint): Transition =
        if (s.urgentHint) m.stay()
        else m.with(s.copy(urgentHint = true), Effect.Log(body), Effect.Speak("urgent_marked", verboseOnly = true), Effect.KickUpload(s.session, urgent = true))

    /** End phrase or silence: close the Session and open the "continue" window (rows 24, 26). */
    private fun close(m: CaptureModel, s: CaptureState.Recording, r: EndReason, endPos: FramePos, now: MonoNanos, det: Detection?) =
        Transition(
            m.copy(state = CaptureState.Closing(s, r, endPos, now + cfg.continueWindowMs * MonoNanos.PER_MS, m.shift?.epoch)),
            listOfNotNull(
                Effect.CloseSession(s.session, r, endPos, det?.let { EventBody.PhraseSpan(it.keyword.id, it.epoch, it.startFrame.value, it.endFrame.value, it.score?.toDouble()) }),
                Effect.KeywordSet(KeywordSetName.CLOSING),
                Effect.Earcon(EarconKind.STOP), Effect.Haptic(HapticPattern.TWO_SHORT),
                if (r == EndReason.SILENCE_TIMEOUT) Effect.Speak("stopped_after_pause") else null,
            ),
        )

    /** Close and seal now (rows 28, 30): → Finalizing. */
    private fun finalize(m: CaptureModel, s: CaptureState.Recording, r: EndReason, endPos: FramePos?, at: MonoNanos) =
        Transition(m, listOf(Effect.CloseSession(s.session, r, endPos), Effect.Earcon(EarconKind.STOP)))
            .then { seal(it, s.session, r, at) }

    /** Rows 29, 37–40: seal what was recorded, then pause. */
    private fun finalizeThenPause(
        m: CaptureModel, s: CaptureState.Recording, r: EndReason, p: PauseReason, at: MonoNanos,
        pause: CaptureEvent.Pause? = null, micLost: Long? = null,
    ): Transition = finalize(m, s, r, null, at)
        .then { if (micLost != null) it.stay(Effect.Earcon(EarconKind.ERROR), Effect.Speak("mic_lost_saved", mapOf("dur" to "${micLost / 1000}"))) else it.stay() }
        .then { if (pause != null) userPause(it, pause) else pauseFor(it, p, at) }
        .let { if (p == PauseReason.PhoneCall) it.cut(s.session) else it }

    /** The call pause entered sealed [session]; its outcome is said when the call ends (T3.5). */
    private fun Transition.cut(session: SessionId): Transition {
        val p = model.state as? CaptureState.Paused ?: return this
        return copy(model = model.copy(state = p.copy(cut = CutReport(session))))
    }

    private fun seal(m: CaptureModel, id: SessionId, r: EndReason, at: MonoNanos) = Transition(
        m.copy(state = CaptureState.Finalizing(id, r, refractoryUntil = at + cfg.wakeRefractoryMs * MonoNanos.PER_MS)),
        listOf(
            Effect.Seal(id, r), Effect.KeywordSet(KeywordSetName.IDLE), Effect.Sensing(SensingMode.IDLE),
            Effect.WakeLock(true, cfg.finalizeWakeLockMs),
        ),
    )

    /**
     * Rscribe T8.5: a voice command heard in a report. Take photo and an asset are logged in the report and carried
     * out anywhere in it; it goes on. A job command (mark in progress, mark fixed, an ETR) or an alert counts only
     * right after the wake phrase that opened the report ([CaptureParams.commandWindowMs]); later, or in a report a
     * button opened, it is the report's own words. An alert is then logged and carried out and the report goes on;
     * a job command was what the scouter opened the report for: it is put away (24 h undo, like a cancel, but with
     * the ack earcon and no "discarded" line), and the command is logged on the shift and carried out.
     */
    private fun command(m: CaptureModel, s: CaptureState.Recording, e: CaptureEvent.KeywordDetected): Transition {
        val k = e.det.keyword
        val cmd = VoiceCommandKeywords.command(k) ?: return m.stay()
        val log = Effect.Log(EventBody.VoiceCommand(cmd.eventName, CommandContext.RECORDING, k.id, cmd.value))
        val justWoken = s.trigger == Trigger.WAKE_WORD && e.at - s.startedAt <= cfg.commandWindowMs * MonoNanos.PER_MS
        if (cmd.needsWake && !justWoken) return m.stay()
        if (!cmd.endsReport) return m.stay(log, Effect.VoiceCommand(cmd, k.id))
        return enterIdle(
            m.copy(state = CaptureState.Idle(e.at)),
            listOf(
                Effect.Log(EventBody.Cancel(CancelVia.PHRASE, k.id)),
                Effect.CloseSession(s.session, EndReason.CANCELLED, null),
                Effect.Trash(s.session),
                log, // after the close: the shift's log only
                Effect.WakeLock(false),
                Effect.KeywordSet(KeywordSetName.IDLE), Effect.Sensing(SensingMode.IDLE),
                Effect.Earcon(EarconKind.ACK),
                Effect.VoiceCommand(cmd, k.id),
                Effect.Notify(NotifyKind.LISTENING),
            ),
            e.at,
        )
    }

    /** Rows 31, 46: discard the Session (24 h undo) and go back to listening. */
    private fun cancel(m: CaptureModel, id: SessionId, at: MonoNanos, via: CancelVia, keywordId: String?, closed: Boolean): Transition =
        enterIdle(
            m.copy(state = CaptureState.Idle(at)),
            listOfNotNull(
                Effect.Log(EventBody.Cancel(via, keywordId)),
                if (closed) null else Effect.CloseSession(id, EndReason.CANCELLED, null),
                Effect.Trash(id),
                Effect.WakeLock(false),
                Effect.KeywordSet(KeywordSetName.IDLE), Effect.Sensing(SensingMode.IDLE),
                Effect.Earcon(EarconKind.DISCARDED), Effect.Speak("discarded_undo"),
                Effect.Notify(NotifyKind.LISTENING),
            ),
            at,
        )

    // ---- Closing ------------------------------------------------------------------------------------

    private fun closing(m: CaptureModel, s: CaptureState.Closing, e: CaptureEvent): Transition = when {
        e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.CONTINUE && continueInWindow(m, s, e) -> { // row 43
            // Keep the audio from the old end so the report has no hole (the server trims "continue"); if the
            // recorder restarted since, from the new epoch's head.
            val from = if (s.endEpoch != null && s.endEpoch == epochOf(m)) s.endFrame else e.writePos
            Transition(
                m.copy(state = s.rec.copy(phase = RecPhase.Active, lastSpeechAt = e.at)),
                listOf(
                    Effect.ReopenSession(s.rec.session, from),
                    Effect.Log(EventBody.Continue(epochOf(m), from.value, gapMs = ((e.at - s.continueUntil) / MonoNanos.PER_MS + cfg.continueWindowMs).toInt().coerceAtLeast(0), keywordId = e.det.keyword.id)),
                    Effect.KeywordSet(KeywordSetName.RECORDING), Effect.Earcon(EarconKind.WAKE),
                ),
            )
        }
        e is CaptureEvent.Tick && e.at > s.continueUntil + cfg.continueGraceMs * MonoNanos.PER_MS ->                     // row 44
            seal(m, s.rec.session, s.reason, e.at)
        e is CaptureEvent.RecordNow || (e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.START) -> // row 45
            seal(m, s.rec.session, s.reason, e.at).then { idle(it.copy(state = CaptureState.Idle(e.at)), CaptureState.Idle(e.at), e) }
        e is CaptureEvent.Discard -> cancel(m, s.rec.session, e.at, cancelVia(e.source), null, closed = true)             // row 46
        e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.CANCEL ->
            cancel(m, s.rec.session, e.at, CancelVia.PHRASE, e.det.keyword.id, closed = true)
        e is CaptureEvent.CallState && e.inCall -> seal(m, s.rec.session, s.reason, e.at).then { pauseFor(it, PauseReason.PhoneCall, e.at) }.cut(s.rec.session)
        e is CaptureEvent.AudioFailed -> seal(m, s.rec.session, s.reason, e.at).then { pauseFor(it, PauseReason.AudioFault(e.code), e.at) }
        else -> m.stay()
    }

    /**
     * Row 43: "continue" within `continueWindowMs` of the stop. Judged by where the phrase **started**
     * (same epoch), since the spotter reports it after it ends; otherwise by when it was heard.
     */
    private fun continueInWindow(m: CaptureModel, s: CaptureState.Closing, e: CaptureEvent.KeywordDetected): Boolean {
        if (e.at <= s.continueUntil) return true
        val sameEpoch = s.endEpoch != null && s.endEpoch == e.det.epoch && e.det.epoch == epochOf(m)
        return sameEpoch && e.det.startFrame.value - s.endFrame.value <= cfg.continueWindowMs * CaptureParams.FRAMES_PER_MS
    }

    // ---- Finalizing ---------------------------------------------------------------------------------

    private fun finalizing(m: CaptureModel, s: CaptureState.Finalizing, e: CaptureEvent): Transition = when {
        e is CaptureEvent.FinalizeDone && e.session == s.session ->                                    // rows 47, 48
            enterIdle(m.copy(state = CaptureState.Idle(e.at, s.refractoryUntil)), finalizeFeedback(m, e, deferred = false) + Effect.Notify(NotifyKind.LISTENING), e.at)
        e is CaptureEvent.RecordNow ->                                                                  // row 49: a button is never blocked
            idle(m.copy(state = CaptureState.Idle(e.at)), CaptureState.Idle(e.at), e).keepUnlessLeftIdle(s)
        e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.START && e.at >= s.refractoryUntil ->
            idle(m.copy(state = CaptureState.Idle(e.at)), CaptureState.Idle(e.at), e).keepUnlessLeftIdle(s)
        e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.START -> m.stay(Effect.Log(wake(e.det, WakeIgnored.REFRACTORY)))
        e is CaptureEvent.ShiftHoursEnded -> stopShift(m, StopReason.SHIFT_HOURS, e.at)
        // Pause and call rules still apply while the seal runs.
        else -> idle(m.copy(state = CaptureState.Idle(e.at, s.refractoryUntil)), CaptureState.Idle(e.at, s.refractoryUntil), e).keepUnlessLeftIdle(s)
    }

    /** If the Idle rules left the model in Idle, stay in [s] (the seal is still running). */
    private fun Transition.keepUnlessLeftIdle(s: CaptureState.Finalizing) =
        if (model.state is CaptureState.Idle) copy(model = model.copy(state = s)) else this

    /** Feedback for a finished seal. While recording, the earcon and speech wait (row 49). */
    private fun finalizeFeedback(m: CaptureModel, e: CaptureEvent.FinalizeDone, deferred: Boolean): List<Effect> =
        if (deferred) listOf(Effect.KickUpload(e.session, urgent = false).takeIf { e.ok }).filterNotNull()
        else if (e.ok) listOf(
            Effect.WakeLock(false),
            Effect.Earcon(if (m.env.online) EarconKind.SAVED else EarconKind.QUEUED_OFFLINE),
            Effect.Speak(if (m.env.online) "saved" else "queued_offline", verboseOnly = true),
            Effect.KickUpload(e.session, urgent = false),
        )
        else listOf(
            Effect.WakeLock(false),
            Effect.Earcon(EarconKind.ERROR),
            Effect.Speak("save_failed", mapOf("reason" to (e.error ?: ""))),
            Effect.Alert(AlertKind.SAVE_FAILED),
        )

    /** Back to Idle; if shift hours ended during the report, stop the shift now (row 42). */
    private fun enterIdle(m: CaptureModel, effects: List<Effect>, at: MonoNanos): Transition {
        val t = Transition(m, effects)
        return if (m.shift?.hoursEnded == true) t.then { stopShift(it, StopReason.SHIFT_HOURS, at) } else t
    }

    // ---- Paused -------------------------------------------------------------------------------------

    private fun paused(m: CaptureModel, s: CaptureState.Paused, e: CaptureEvent): Transition {
        val r = s.reason
        return when {
            r is PauseReason.PhoneCall && e is CaptureEvent.CallState && !e.inCall ->                // row 53
                resume(m, e.at, refractory = cfg.callResumeDelayMs, notice = afterCall(s.cut))
            // The call silenced us before its mode change arrived: it is the call, said nothing more.
            e is CaptureEvent.CallState && e.inCall && (r is PauseReason.MicInUseByOtherApp || r is PauseReason.MicBlocked) ->
                pauseFor(m, PauseReason.PhoneCall, e.at).let { t ->
                    val p = t.model.state as CaptureState.Paused
                    Transition(
                        t.model.copy(state = p.copy(since = s.since, cut = s.cut)),
                        listOfNotNull(if (r is PauseReason.MicBlocked) Effect.Alert(AlertKind.MIC_BLOCKED, cancel = true) else null) + t.effects,
                    )
                }
            r is PauseReason.MicInUseByOtherApp && e is CaptureEvent.ClientSilenced && !e.silenced ->  // row 54
                resume(m, e.at)
            r is PauseReason.MicBlocked && (e is CaptureEvent.ZeroRun && e.ended || e is CaptureEvent.ClientSilenced && !e.silenced) -> // row 55
                resume(m, e.at, extra = listOf(Effect.Alert(AlertKind.MIC_BLOCKED, cancel = true)))
            r is PauseReason.User && (e is CaptureEvent.Resume || (e is CaptureEvent.Tick && s.resumeAt != null && e.at >= s.resumeAt)) -> // row 56
                if (m.env.micGranted) resume(m, e.at, EpochReason.RESUME) else m.stay(Effect.Alert(AlertKind.PERMISSION_LOST))
            r is PauseReason.StorageFull && e is CaptureEvent.Storage && e.freeBytes >= cfg.minFreeToStartBytes -> resume(m, e.at, EpochReason.RESUME) // row 57
            r is PauseReason.LowBattery && e is CaptureEvent.Battery && (e.pct >= cfg.resumeBatteryPct || e.charging) -> resume(m, e.at, EpochReason.RESUME)
            r is PauseReason.Thermal && e is CaptureEvent.ThermalChanged && e.status <= ThermalStatus.MODERATE -> resume(m, e.at, EpochReason.RESUME)
            r is PauseReason.AudioFault && e is CaptureEvent.Resume ->                                // row 59
                if (m.env.micGranted) resume(m.copy(env = m.env.copy(audioErrors = 0)), e.at, EpochReason.MANUAL, force = true)
                else m.stay(Effect.Alert(AlertKind.PERMISSION_LOST))
            r is PauseReason.PermissionMissing && e is CaptureEvent.PermissionChanged && e.granted && e.perm == r.perm ->
                resume(m, e.at, EpochReason.RESUME)
            e is CaptureEvent.RecordNow ->                                                            // row 58
                if (r !is PauseReason.PhoneCall && r !is PauseReason.MicBlocked && r !is PauseReason.MicInUseByOtherApp && blockReason(m.env) == null)
                    startRecording(m, e.source, e.writePos, cfg.effectivePreRollButtonMs, e.at, button(e.source, pressed(e)), hazard(e))
                else m.stay(Effect.Earcon(EarconKind.ERROR), Effect.Speak(speakKey(r)))
            e is CaptureEvent.Pause && r !is PauseReason.User -> userPause(m, e)
            e is CaptureEvent.ShiftHoursEnded -> stopShift(m, StopReason.SHIFT_HOURS, e.at)
            else -> m.stay()
        }
    }

    /**
     * Paused → Idle. [restart]: reopen the recorder if a pause stopped it ([force]: even if it should
     * be running, after an audio fault). [refractory]: no wake for that long (after a call, E1).
     * [notice]: the spoken line (T3.5). Resumed into a call the reducer already knows of: paused for it.
     */
    private fun resume(
        m: CaptureModel, at: MonoNanos, restart: EpochReason? = null, refractory: Long = 0,
        extra: List<Effect> = emptyList(), force: Boolean = false,
        notice: Effect.Speak = Effect.Speak("listening_resumed", verboseOnly = true),
    ): Transition {
        val audioOff = m.shift?.audioOn != true
        val t = Transition(
            m.copy(state = CaptureState.Idle(at, if (refractory > 0) at + refractory * MonoNanos.PER_MS else null)),
            listOfNotNull(
                if (restart != null && (audioOff || force)) Effect.StartAudio(restart) else null,
                Effect.Sensing(SensingMode.IDLE),
                Effect.KeywordSet(KeywordSetName.IDLE),
                Effect.Earcon(EarconKind.RESUMED),
            ) + extra + notice + Effect.Notify(NotifyKind.LISTENING),
        )
        return if (m.env.inCall) t.then { pauseFor(it, PauseReason.PhoneCall, at) } else t
    }

    /**
     * Row 53: nothing could be said during the call, so a report it cut is told now: saved, or not
     * (the failure's alert is already posted). Otherwise the plain resume line.
     */
    private fun afterCall(cut: CutReport?): Effect.Speak = when (cut?.saved) {
        true -> Effect.Speak("call_report_saved")
        false -> Effect.Speak("call_report_not_saved")
        null -> Effect.Speak("listening_resumed", verboseOnly = true)
    }

    private fun pauseFor(m: CaptureModel, reason: PauseReason, at: MonoNanos): Transition {
        val effects = when (reason) {
            PauseReason.PhoneCall -> listOf()                                                             // row 11: no earcon in a call
            PauseReason.MicInUseByOtherApp -> listOf(Effect.Earcon(EarconKind.PAUSED), Effect.Speak("mic_in_use"))          // row 12
            PauseReason.MicBlocked -> listOf(Effect.Earcon(EarconKind.ERROR), Effect.Speak("mic_blocked"), Effect.Alert(AlertKind.MIC_BLOCKED)) // row 13
            // rows 15, 39: nothing can be saved, so the mic is released (red team); resuming reopens it (row 57).
            PauseReason.StorageFull -> listOf(Effect.StopAudio, Effect.Speak("storage_full"), Effect.Alert(AlertKind.STORAGE_FULL))
            PauseReason.LowBattery -> listOf(Effect.StopAudio, Effect.Speak("battery_low_paused"), Effect.Alert(AlertKind.LOW_BATTERY)) // rows 16, 40
            PauseReason.Thermal -> listOf(Effect.StopAudio)                                               // row 17
            is PauseReason.AudioFault -> listOf(Effect.StopAudio, Effect.Alert(AlertKind.TAP_TO_RESUME))  // row 19
            is PauseReason.PermissionMissing -> listOf(Effect.StopAudio, Effect.Alert(AlertKind.PERMISSION_LOST))
            is PauseReason.User -> return userPause(m, CaptureEvent.Pause(at, reason.resumeAt))
        }
        val auto = reason !is PauseReason.AudioFault && reason !is PauseReason.PermissionMissing
        return Transition(
            m.copy(state = CaptureState.Paused(reason, at, resumeAt = null, autoResume = auto)),
            listOf(Effect.KeywordSet(KeywordSetName.NONE)) + effects + Effect.Notify(NotifyKind.PAUSED),
        )
    }

    /**
     * Row 14: the recorder stops, so the privacy indicator goes off. Spoken: for how long (04 §5.4,
     * every pause path gives the same earcon and line).
     */
    private fun userPause(m: CaptureModel, e: CaptureEvent.Pause) = Transition(
        m.copy(state = CaptureState.Paused(PauseReason.User(e.resumeAt), e.at, e.resumeAt, autoResume = e.resumeAt != null)),
        listOf(
            Effect.KeywordSet(KeywordSetName.NONE), Effect.StopAudio, Effect.Sensing(SensingMode.PAUSED),
            Effect.Earcon(EarconKind.PAUSED),
            if (e.resumeAt == null) Effect.Speak("paused_until_resume", verboseOnly = true)
            else Effect.Speak("paused_for", mapOf("min" to "${pauseMinutes(e.at, e.resumeAt)}"), verboseOnly = true),
            Effect.Notify(NotifyKind.PAUSED),
        ),
    )

    /** Whole minutes, rounded up (a 90 s pause is said as 2 minutes). */
    private fun pauseMinutes(from: MonoNanos, to: MonoNanos): Long =
        ((to - from) / MonoNanos.PER_MS + 59_999) / 60_000

    // ---- Stopping -----------------------------------------------------------------------------------

    private fun stopShift(m: CaptureModel, reason: StopReason, at: MonoNanos): Transition {
        val shift = m.shift
        if (m.state == CaptureState.Off || shift == null) return m.stay(Effect.StopSelf)
        if (m.state is CaptureState.Stopping) return m.stay()
        val seal = ArrayList<Effect>()
        val pending = when (val s = m.state) {
            is CaptureState.Recording -> {
                seal += Effect.CloseSession(s.session, EndReason.SHIFT_STOP, null)
                seal += Effect.Seal(s.session, EndReason.SHIFT_STOP)
                setOf(s.session)
            }
            is CaptureState.Closing -> {
                seal += Effect.Seal(s.rec.session, s.reason)
                setOf(s.rec.session)
            }
            is CaptureState.Finalizing -> setOf(s.session)
            else -> emptySet()
        }
        val t = Transition(
            m.copy(state = CaptureState.Stopping(reason, at, pending)),
            seal + listOf(
                Effect.StopAudio, Effect.Sensing(SensingMode.OFF), Effect.KeywordSet(KeywordSetName.NONE), Effect.ClearRoute,
                Effect.Earcon(EarconKind.OFF), Effect.Speak("listening_off"), Effect.Notify(NotifyKind.STOPPING),
            ),
        )
        return if (pending.isEmpty()) t.then { toOff(it) } else t
    }

    private fun stopping(m: CaptureModel, s: CaptureState.Stopping, e: CaptureEvent): Transition = when {
        e is CaptureEvent.FinalizeDone && e.session in s.pendingSeals -> {                               // row 51
            val left = s.pendingSeals - e.session
            val mm = m.copy(state = s.copy(pendingSeals = left))
            if (left.isEmpty()) toOff(mm) else mm.stay()
        }
        e is CaptureEvent.Tick && (e.at - s.since) / MonoNanos.PER_MS > cfg.stoppingTimeoutMs -> toOff(m) // row 52
        else -> m.stay()
    }

    private fun toOff(m: CaptureModel): Transition = Transition(
        m.copy(state = CaptureState.Off, shift = null),
        listOfNotNull(
            Effect.WakeLock(false),
            Effect.KickUpload(null, urgent = false),
            m.shift?.let { Effect.CloseShift(it.id) },
            Effect.StopForeground,
            Effect.StopSelf,
        ),
    )

    // ---- post-processing ----------------------------------------------------------------------------

    private fun finish(before: CaptureModel, e: CaptureEvent, t: Transition): Transition {
        var model = t.model
        var effects = t.effects
        if (model.env.inCall) effects = effects.filter { it !is Effect.Earcon && it !is Effect.Speak }
        effects = effects.flatMap { f ->
            val twin = (f as? Effect.Earcon)?.let { HapticPattern.twinOf(it.kind) }
            if (twin == null) listOf(f) else listOf(f, Effect.Haptic(twin))
        }
        effects.lastOrNull { it is Effect.StartAudio || it == Effect.StopAudio }?.let { last ->
            model.shift?.let { model = model.copy(shift = it.copy(audioOn = last is Effect.StartAudio)) }
        }
        if (model.state::class != before.state::class) {
            val log = Effect.Log(EventBody.State(before.state.wire, model.state.wire, eventName(e), reasonOf(model.state)))
            val i = effects.indexOfFirst { it is Effect.CloseShift }
            effects = if (i < 0) effects + log else effects.subList(0, i) + log + effects.subList(i, effects.size)
            effects = effects + Effect.PersistSnapshot(model)
        }
        return Transition(model, effects)
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private fun CaptureModel.stay(vararg effects: Effect) = Transition(this, effects.toList())
    private fun CaptureModel.with(s: CaptureState, vararg effects: Effect) = Transition(copy(state = s), effects.toList())

    private fun epochOf(m: CaptureModel) = m.shift?.epoch ?: 0

    /**
     * Rows 12, 29: silenced while another app records is E16 (it resumes when the app lets go); while
     * nobody does, the system silenced us: on Android 12+ that is the mic toggle (E2, found on the
     * Android 17 emulator), told as blocked, with the alert that says how to fix it.
     */
    private fun silencedReason(env: Env): PauseReason =
        if (env.silencedBySystem) PauseReason.MicBlocked else PauseReason.MicInUseByOtherApp

    /** 08 §2.3: the first reason a recording can't start now, or null. */
    fun blockReason(env: Env): PauseReason? = when {
        !env.micGranted -> PauseReason.PermissionMissing(Permissions.RECORD_AUDIO)
        env.inCall -> PauseReason.PhoneCall
        env.freeBytes < cfg.minFreeToRecordBytes -> PauseReason.StorageFull
        env.batteryPct <= cfg.criticalBatteryPct && !env.charging -> PauseReason.LowBattery
        env.thermal >= ThermalStatus.CRITICAL -> PauseReason.Thermal
        else -> null
    }

    private fun speakKey(r: PauseReason) = when (r) {
        is PauseReason.PermissionMissing -> "mic_permission_missing"
        PauseReason.PhoneCall -> "in_call"
        PauseReason.StorageFull -> "storage_full"
        PauseReason.LowBattery -> "battery_low"
        PauseReason.Thermal -> "too_hot"
        PauseReason.MicBlocked -> "mic_blocked"
        PauseReason.MicInUseByOtherApp -> "mic_in_use"
        is PauseReason.AudioFault -> "mic_fault"
        is PauseReason.User -> "paused"
    }

    private fun wake(d: Detection, ignored: WakeIgnored?) = EventBody.Wake(
        engine = d.engineId, modelId = d.modelId, keywordId = d.keyword.id, epoch = d.epoch,
        startFrame = d.startFrame.value, endFrame = d.endFrame.value, phrase = d.keyword.phrase,
        score = d.score?.toDouble(), ignored = ignored,
    )

    private fun endCandidate(d: Detection) =
        EventBody.EndCandidate(d.keyword.id, d.epoch, d.startFrame.value, d.endFrame.value, d.score?.toDouble())

    private fun endRejected(d: Detection) =
        EventBody.EndRejected(d.keyword.id, d.epoch, d.startFrame.value, d.endFrame.value, d.score?.toDouble())

    private fun button(source: Trigger, action: ButtonAction): Effect.Log? = buttonSource(source)?.let { Effect.Log(EventBody.Button(it, action)) }

    private fun cancelVia(t: Trigger) = if (t == Trigger.NOTIFICATION) CancelVia.NOTIFICATION else CancelVia.BUTTON

    private fun reasonOf(s: CaptureState): String? = when (s) {
        is CaptureState.Finalizing -> s.reason.wireName()
        is CaptureState.Closing -> s.reason.wireName()
        is CaptureState.Paused -> s.reason.wire
        is CaptureState.Stopping -> s.reason.wire
        else -> null
    }

    companion object {
        /** `route_change` wire values of mics that can go away mid-Session (`MicRoute.isExternal`). */
        val EXTERNAL_MICS = setOf("wired", "usb", "bt_sco", "ble_headset")

        fun buttonSource(t: Trigger): ButtonSource? = when (t) {
            Trigger.APP_BUTTON -> ButtonSource.APP
            Trigger.NOTIFICATION -> ButtonSource.NOTIFICATION
            Trigger.WIDGET -> ButtonSource.WIDGET
            Trigger.TILE -> ButtonSource.TILE
            Trigger.MEDIA_BUTTON -> ButtonSource.MEDIA_BUTTON
            Trigger.WAKE_WORD, Trigger.VOICE_COMMAND, Trigger.SYSTEM -> null
        }

        /** `StartShift` → `start_shift`. */
        fun eventName(e: CaptureEvent): String =
            e.javaClass.simpleName.replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase()
    }
}

/** Wire value of a trigger (`app_button`, `notification`, …). */
val Trigger.wire: String get() = name.lowercase()

internal fun EndReason.wireName(): String = name.lowercase()
