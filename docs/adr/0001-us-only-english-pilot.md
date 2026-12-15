# US-only, English-only pilot

The research in `docs/android-research/` assumed an India pilot in many places: Kannada-English STT, the DPDP Act, budget Xiaomi phones and an on-site Mac Studio server. On 2026-12-10 we decided that the product and its first pilot are **US only, in US English only**. The users are in the US, and supporting Kannada would have narrowed the STT and keyword-spotting engines we could use, for no customer.

## Consequences

- Locale is `en-US` for UI, TTS read-back and trigger phrases. Strings stay translatable so Spanish can be added later, but no non-English engine work is planned.
- US privacy law is in scope from the start: BIPA (Illinois) and CUBI (Texas) for any voiceprint, and all-party-consent states for bystanders. As a result, the app does **no speaker identification of any kind**, including wearer verification, until legal review says otherwise.
- The Kannada `testset/` and the ESP32 firmware move to `legacy/`. English field recordings replace them as eval data.
- Test devices are a Pixel and a Samsung. Xiaomi drops off the required list.
