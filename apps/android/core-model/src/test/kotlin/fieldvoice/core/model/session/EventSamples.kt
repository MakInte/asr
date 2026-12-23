package fieldvoice.core.model.session

import fieldvoice.core.model.session.EventBody.*

/** One fully-populated instance of every event body, so naming mistakes in rarely-used types are caught. */
object EventSamples {
    private const val ULID_A = "01JF3Z8Q4K7M2N5P8R1S3T6V9W"
    private const val ULID_B = "01JF3Y0A1B2C3D4E5F6G7H8J9K"
    private val span = PhraseSpan("end.end_report", 0, 100, 200, 0.8)

    fun all(): List<EventBody> = listOf(
        SessionStart(ULID_A, ULID_B, Trigger.APP_BUTTON, 0, 16_000, 500, SessionPurpose.REPORT),
        ClockAnchor(1_765_390_000_000, "America/Denver", AnchorReason.PERIODIC, 1_765_390_000_100, 42),
        AudioEpochStart(0, 16_000, AudioSource.VOICE_RECOGNITION, DeviceType.BUILTIN, EpochReason.SHIFT_START, "Built-in mic"),
        AudioAnchor(0, 32_000, 32_000, "boottime"),
        Wake("sherpa-kws", "kws-1", "start.hey_crew", 0, 10, 20, "hey crew", 0.7, WakeIgnored.REFRACTORY),
        Button(ButtonSource.HEADSET_HOOK, ButtonAction.URGENT, 79),
        EndCandidate("end.end_report", 0, 100, 200, 0.6),
        EndRejected("end.end_report", 0, 100, 200, 0.4),
        End(EndReason.END_PHRASE, 0, 300, span, 700),
        Continue(0, 400, 1_500, "cmd.continue"),
        Cancel(CancelVia.PHRASE, "cmd.cancel"),
        Vad(true, 0, 500, 1_200),
        Command(CommandRole.CONFIRM, "cmd.confirm", CommandContext.REVIEW, 0.9, "location", "rpt_1"),
        UrgentHint(UrgentVia.KEYWORD, "urgent.hazard"),
        VoiceCommand(VoiceCommandName.ASSET, CommandContext.RECORDING, "asset.p4417", "P4417"),
        Location(39.74, -104.99, LocationProvider.FUSED, 3.5, 1_600.0, 2.0, 12.0, 0.5, 359.9, 4.0,
            1_765_390_000_000, 12_345.6, false, false, LocationMode.RECORDING),
        Heading(270.0, HeadingSource.ROTATION_VECTOR, 3, 7.5, 277.5, -10.0, 2.0),
        Activity(ActivityKind.IN_VEHICLE, ActivityTransition.ENTER, ActivitySource.TRANSITION_API),
        RouteChange("builtin", "bt_sco", RouteReason.REQUESTED, 850),
        Gap(0, 600, GapCause.OVERRUN, 700),
        MicState(true, MicCause.ZERO_RUN),
        State("IdleListening", "Recording", "Wake", "wake_word"),
        Chunk(1, 0, 0, 480_000, "a".repeat(64)),
        Battery(81, false, true, 31.5),
        Network(true, Transport.CELLULAR, true, false),
        Thermal(ThermalStatus.MODERATE),
        ClockChange(ClockChangeKind.TIMEZONE, "America/Denver", "America/Chicago"),
        Error("flac_encode", "MediaCodec threw"),
    )
}
