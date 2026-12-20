# Phone connectivity and outside dependencies for a fully on-premises Birdseye server

Scope: how Birdseye's Android field app (native Kotlin, minSdk 29, shift-time microphone|location foreground service) can work with a utility-hosted server (FastAPI, Postgres/PostGIS, Keycloak, object storage) without depending on any outside server-side service. US only. Researched 2026-12-17.

Evidence labels used below:
- **[doc]**: read directly from the primary source page.
- **[snippet]**: taken only from search-result summaries, without opening the full page. Confirm before quoting.
- **[unverified]**: my own reasoning or general knowledge, with no source fetched in this pass.

---

## 1. Reaching the on-prem server from phones on cellular

### Takeaway
There are three workable patterns, and none of them needs an outside SaaS service:
- **(a) DMZ reverse proxy.** A proxy in the utility's DMZ terminates TLS (with optional mTLS) and forwards to Keycloak and FastAPI. Birdseye's DPoP binding and certificate pinning sit on top.
- **(b) Device-level VPN.** An always-on VPN, either the utility's existing mobile VPN (often Absolute Secure Access, formerly NetMotion, at co-ops) or a self-hosted WireGuard/Headscale tailnet.
- **(c) Carrier private network or APN.** For example Verizon Mobile Private Network, or FirstNet for eligible utilities.

Co-ops already run (b) and (c) for laptops in trucks, so Birdseye should support (a) as the baseline and run unchanged inside (b) or (c).

### Cited Findings
- **Absolute Secure Access (formerly NetMotion), co-op use [doc/snippet].** Absolute says NetMotion is now Absolute Secure Access, acquired July 2021. Its case study for 4-County Electric, a rural co-op, describes linemen with laptops in service vehicles who start up once and keep a connection all day despite weak cellular coverage. These are vendor-reported claims. — [Absolute: 4-County Electric case study](https://absolute.com/customers/case-studies/4-county-electric); [Absolute energy & utilities use case](https://www.absolute.com/use-case/energy-utilities-ensure-access-resilience-in-the-field)
- **Other utility VPN case studies (vendor-reported) [snippet].**
  - TasNetworks (about 700 field workers) moved from an SSL VPN that couldn't scale to Absolute Secure Access, and reports 25% less data usage.
  - Enexis field workers previously re-connected to a VPN up to 20 times a day.
  - Yorkshire Water grew from 2,600 to 10,000 licences.

  Sources: [TasNetworks](https://www.absolute.com/customers/case-studies/tasnetworks); [Enexis](https://absolute.com/media/8869/cs-enexis.pdf); [Yorkshire Water](https://absolute.com/customers/case-studies/yorkshire-water). There is also an Absolute + AT&T carrier bundle page: [Absolute + AT&T](https://absolute.com/solutions/hubs/carriers/absolute-plus-att).
- **Verizon Mobile Private Network [snippet].** Verizon describes it as a wireless access solution that keeps enterprise traffic off the public internet. Devices can use the enterprise's own IP addressing, and it is the wireless access method for Verizon Private IP (MPLS). — [Verizon Mobile Private Network](https://www.verizon.com/business/products/networks/connectivity/mobile-private-network/); [Verizon Private IP](https://www.verizon.com/business/products/networks/connectivity/private-ip/)
  - No current published pricing was found. An old press release mentions a $500 one-time static-IP setup fee, which is likely outdated. A 2019 solution brief limited split-data routing to specific Cisco and Cradlepoint devices. — [Verizon Wireless Private Network solution brief](https://verizon.com/business/resources/solutionsbriefs/verizon_wireless_private_network_sb.pdf)
- **Verizon at co-ops [snippet].** Dakota Valley Electric Cooperative used Verizon 4G LTE plus Private IP for smart metering. That is AMI, not phones. — [Verizon: Dakota Valley Electric](https://espanol.verizon.com/business/resources/customer-success-stories/dakota-valley)
- **FirstNet at co-ops [snippet].** Oklahoma Electric Cooperative joined FirstNet so linemen can communicate, reach reports and use mapping during disasters. FirstNet also positions itself for everyday utility operations, citing Atmos Energy. Utilities are "extended primary" users. — [FirstNet: Oklahoma Electric Cooperative](https://beta.firstnet.gov/oklahoma-electric-cooperative-joins-firstnet-connect-lineman-during-disasters-and-emergencies) (the fetch failed with a TLS certificate mismatch, so this is from a search snippet only); [FirstNet: lifeline for utility operators](https://firstnet.gov/newsroom/blog/firstnet-provides-lifeline-utility-operators); [FirstNet extended primary users](https://www.firstnet.gov/tags/disciplines/extended-primary-users)
- **Private LTE for co-ops [snippet].** In 2024 NRTC, Southern Linc and Anterix signed agreements with Ericsson to offer private 4G/5G networks to electric co-ops on 900 MHz spectrum. — [Ericsson press release](https://www.ericsson.com/en/press-releases/6/2024/ericsson-nrtc-southern-linc-and-anterix-ink-landmark-agreements); [RCR Wireless 2024-08-07](https://www.rcrwireless.com/20240807/private-networks/ericsson-and-anterix-to-sell-private-4g-5g-to-electric-co-ops-in-the-us)
- **Headscale [snippet].** Tailscale's Android app officially supports an "Alternate coordination server URL" for a self-managed Headscale instance (docs validated January 2026). Older Headscale README copies say the Android client had to be self-compiled, which now looks outdated. — [Tailscale: custom coordination server](https://tailscale.com/docs/how-to/set-up-custom-coordination-server?tab=android)
- **Android always-on VPN (device policy).**
  - [unverified] `DevicePolicyManager.setAlwaysOnVpnPackage(admin, pkg, lockdown, lockdownAllowlist)` exists in AOSP. The fetched DPC security page did not cover it, and the `/work/dpc/network` page returned 404.
  - [doc] The DPC can push client certificates silently with `installKeyPair()`, which is useful for mTLS client certs. — [Android DPC security](https://developer.android.com/work/dpc/security)

### Inferences
- **Recommended baseline [unverified, design reasoning].** Put a reverse proxy in the DMZ (nginx, Envoy or HAProxy) that exposes only `/auth` (Keycloak) and `/api` on 443.
  - Require DPoP-bound tokens. Optionally add mTLS with a per-device client certificate issued at enrolment by a utility CA. This works on any carrier, with or without a VPN, and adds no outside dependency.
  - Certificate pinning should pin the utility's own CA or SPKI, not a public CA. Plan rotation: pin a backup key.
- **Cheapest additional layer [unverified].** For utilities that already run a mobile VPN (Absolute Secure Access, Palo Alto GlobalProtect, Cisco AnyConnect) and an MDM, a per-app VPN or always-on VPN that includes Birdseye. Birdseye then needs no public DNS name at all.
- **Headscale/WireGuard [unverified].** A plausible fit for small co-ops with no VPN. Note that Tailscale clients may still try public DERP relays and log servers unless they are configured for self-hosted DERP. This needs checking before claiming "no outside calls".
- **Carrier networks [unverified].** A carrier private network (Verizon MPN, AT&T APN, FirstNet) is the carrier's service, not a third-party server. Utilities already accept it for SCADA backhaul and AMI. It is acceptable under the constraint but costs money and needs contract time, so treat it as optional.

### Gaps
- No published pricing for Verizon MPN, an AT&T private APN, or FirstNet plans for utilities.
- I did not find an independent (non-vendor) survey of what share of US co-ops use a mobile VPN, a private APN or FirstNet for field laptops and AVL.
- I did not confirm the exact DPM always-on VPN API or per-app VPN behaviour in Intune and Workspace ONE for Android Enterprise.
- I did not check whether the Tailscale Android client makes any calls to Tailscale-hosted infrastructure (log tail, DERP map) when pointed at Headscale.

---

## 2. Push without FCM

### Takeaway
FCM is not needed. Alerts matter only during a shift, and during a shift Birdseye already runs a foreground service. Android's own resource table says a process running a foreground service has **no network restrictions**, so a long-lived SSE or WebSocket connection (or long-poll) to the on-prem server is permitted. ntfy's FCM-free build relies on exactly this mechanism to deliver messages even in Doze.

Outside shifts, fall back to "sync when the app is opened" or a WorkManager poll at a 15-minute or longer interval. Optionally, self-host ntfy as a UnifiedPush distributor.

### Cited Findings
- **Doze restrictions [doc].** Doze "suspends network access", ignores wakelocks, and defers jobs and alarms to maintenance windows. The Doze page tells developers to use FCM if they need a persistent connection. — [Android: Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby)
- **Foreground-service process state [doc].** In the "Resource limits based on app state" table, the row "App process is running a foreground service" has Network = **"No restrictions"**. — [Android: power management restrictions](https://developer.android.com/topic/performance/power/power-details)
  - The same page's device-state table says network is "Restricted during doze". The two tables appear to conflict. The page notes that app state can supersede bucket limits, but it does not say explicitly that FGS overrides Doze. ntfy's evidence below suggests it does in practice.
- **Battery-optimization exemption [doc].** Apps that cannot use FCM because of a "technical dependency on another messaging service", including enterprise VoIP, are listed as acceptable cases for `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, and so are safety apps. A partially exempt app "can use the network and hold partial wake locks during Doze". The Google Play policy restriction does not apply to MDM-distributed apps. — [Android: Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby)
- **ntfy instant delivery [doc].** ntfy says instant delivery receives messages "even when your phone is in doze mode" and is "achieved with a foreground service". Without it, "messages may arrive with a significant delay".
  - In the F-Droid build, which has no Firebase, "all subscriptions use instant delivery by default".
  - Self-hosted servers never use Firebase. Only ntfy.sh in the Google Play flavor does. — [ntfy: phone subscription docs](https://docs.ntfy.sh/subscribe/phone/)
- **ntfy as a UnifiedPush distributor [doc].** It connects over WebSockets by default, with an HTTP JSON stream as the alternative. It can point at a self-hosted server URL and asks for a battery-optimization exemption. The docs recommend enabling authentication and making `up*` topics write-only. — [UnifiedPush: ntfy distributor](https://unifiedpush.org/users/distributors/ntfy/)
- **Intune polling without GMS [doc].** Without GMS, MDM vendors fall back to polling. Intune AOSP/DA devices check in about every 15 minutes, and some tasks take up to 8 hours. — [Microsoft Learn: Intune without GMS](https://learn.microsoft.com/en-us/mem/intune/apps/manage-without-gms)
- **Job quotas while running an FGS [doc].** Android 16 changed job quotas: jobs now have execution limits even while an FGS runs. Use the FGS's own coroutine or thread for the connection, not WorkManager. — [Android: power management restrictions](https://developer.android.com/topic/performance/power/power-details)

### Inferences
- **During a shift [unverified].** Hold one SSE stream from the FGS to `/api/events` (or a WebSocket), with a server heartbeat every 25–60 s to survive carrier NAT timeouts. Reconnect with jittered backoff, plus a `Last-Event-ID` resume so no alert is lost.
  - Content-free "sync" pings keep the existing design: the client pulls the payload over the authenticated API.
  - Battery cost of a mostly idle TCP connection with heartbeats is usually small next to continuous GNSS and microphone use, but it has **not been measured for Birdseye**. Benchmark it on the field-device model.
- **Off shift [unverified].** No real-time delivery is needed. The app syncs on open, plus an optional periodic WorkManager job at 15 minutes or more, accepting Doze deferral.
- **Self-hosted ntfy/UnifiedPush [unverified].** Only worth it if alerts must reach phones *off shift* without FCM. It adds a second app (the ntfy distributor) on every device. For Birdseye, an in-app FGS connection is simpler.
- **Remove FCM entirely [unverified].** Firebase's SDK contacts Google endpoints (installation IDs, tokens). The Firebase Messaging dependency should be removed from the on-prem build flavor, not just left unused.

### Gaps
- No measured battery figures for an FGS-held SSE or WebSocket connection on cellular, from Google or ntfy.
- OEM battery killers (Samsung "deep sleeping apps") may still kill FGS apps. Not researched in this pass. MDM can usually allowlist the app.
- No primary statement from Google that an FGS process is exempt from the Doze *network* restriction. The inference rests on the app-state table plus ntfy's observed behaviour.

---

## 3. App distribution without Google servers

### Takeaway
Managed Google Play private apps still put the APK on Google's servers. MDM line-of-business (LOB) APK push keeps the binary on-prem (for on-prem MDM) or in the MDM vendor's cloud (for SaaS MDM). Standard Android Enterprise (work profile or fully managed with a managed Google Play account) assumes GMS and Google enrolment. A "closed network" Android Enterprise enrolment without a Google account exists (Workspace ONE, Ivanti), but it loses Play-based silent installs, so apps must be pushed as APKs.

Practical recommendations:
- Ship a signed APK for LOB push from the utility's MDM.
- Optionally host a self-hosted F-Droid-style repo.
- Keep Managed Google Play as an option for utilities that accept it.

### Cited Findings
- **Intune without GMS [doc].**
  - "Microsoft Intune uses Google Mobile Services (GMS) to communicate with the Microsoft Intune company portal when managing Android devices."
  - Without GMS: "Apps of type Android are not available. Use Line-of-business app instead"; the Play Integrity verdict is unavailable for conditional launch.
  - The Company Portal can be sideloaded but "doesn't receive updates or fixes automatically".
  - Source: [Microsoft Learn: Intune without GMS](https://learn.microsoft.com/en-us/mem/intune/apps/manage-without-gms)
- **Intune AOSP mode and LOB scope [snippet].** Intune offers AOSP device management for corporate devices without GMS, while "Android Enterprise ... requires the devices be integrated with GMS". Direct LOB deployment is supported only for Android Enterprise fully managed and dedicated devices. — [Microsoft Learn: Intune Android LOB apps](https://learn.microsoft.com/th-th/mem/intune/apps/lob-apps-android); [Microsoft Learn: AOSP corporate user-associated setup](https://learn.microsoft.com/en-ie/Intune/device-enrollment/android/setup-aosp-corporate-user-associated)
- **Workspace ONE closed-network enrolment [doc].** Workspace ONE UEM 1908 added Android Enterprise work-managed enrolment "without the creation and assignment of a managed Google Play account", for closed networks.
  - Limits: "No silent app install via Google Play"; "The only means of pushing apps is sideloading APKs"; "No OEMConfig for public apps (relies on Play API)".
  - The author notes "Google only supports Android Enterprise on GMS devices".
  - The article is dated 2019; current Omnissa docs still describe the mode [snippet].
  - Sources: [Bayton 2019](https://bayton.org/blog/2019/08/vmware-ws1-uem-1908-supports-android-enterprise-enrolments-on-closed-networks-and-aosp-devices/); [Omnissa Android device management](https://docs.omnissa.com/android-device-management-V2410/AWT-AFWINTRODUCTION)
- **Ivanti closed-network / AOSP deployment [snippet].** Ivanti (MobileIron) Core documents a closed-network / AOSP deployment; Core is an on-prem MDM. — [Ivanti Core: AOSP overview](https://help.ivanti.com/mi/help/en_us/CORE/11.2.0.0/dmga/DMGfiles/AOSP_Overview.htm)
- **Unknown-source blocking [doc].** `DISALLOW_INSTALL_UNKNOWN_SOURCES` blocks sideloading by users. Apps installed by the device owner or DPC are unaffected [unverified]. The device-wide unknown-source block for work profiles uses a Google Play managed configuration, so it is a Play dependency. — [Android DPC security](https://developer.android.com/work/dpc/security)

### Inferences
- **Hosting [unverified].** Most US co-ops run SaaS MDM (Intune, Workspace ONE), which is itself an outside service. The utility has already accepted it, so Birdseye distribution through it adds no *new* outside dependency. Birdseye should not *require* any specific channel.
- **Self-update [unverified].** If no MDM exists, an in-app updater that downloads signed APKs from the on-prem server is possible, but it needs the "install unknown apps" permission. Pin the APK signing certificate. An F-Droid repo (`fdroidserver`) is an off-the-shelf alternative.
- **Work profile on personal phones (BYOD) [unverified].** Work profiles in practice need Google; most crews get corporate-owned devices, so this is low priority.

### Gaps
- Not checked: MaaS360 and Esper docs on LOB push for non-GMS or closed-network devices. Esper is known for AOSP fleets [unverified].
- No primary survey of utility attitudes toward Managed Google Play.

---

## 4. Attestation without contacting Google at run time

### Takeaway
Key Attestation chain verification is fully offline. It is signature checks against pinned Google roots, which are published on the docs page and as JSON. The **revocation status list** is a plain JSON file served from a Google URL with a Cache-Control header. It can be fetched by an outbound-proxy job or carried in through a one-way import, then served locally. Verification works offline with a stale-but-recent list.

Play Integrity needs Google's servers and should be dropped from the on-prem build. Use Key Attestation's `verifiedBootState`, `deviceLocked`, `osPatchLevel` and app package/signature fields as the local tamper signal.

### Cited Findings
- **Root certificates [doc].** Google publishes the trusted roots (two RSA roots, a 2025 ECDSA "Key Attestation CA1" root valid 2025-07-17 to 2035-07-15, and an ML-DSA-87 PQC root valid 2026-10-30 to 2036-10-30). They are listed on the page and as a JSON array at `https://android.googleapis.com/attestation/root`. — [Android: key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)
- **Verify off-device [doc].** "Send the certificates to a separate server that you trust for validation." Validation must not happen on the device itself. — [Android: key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)
- **Revocation list [doc].** The list is "maintained by Google and published at: https://android.googleapis.com/attestation/status. The `Cache-Control` header ... determines how often to check for updates so a network request is not required for every certificate being verified."
  - The format is JSON `{entries: {serialHex: {status: REVOKED|SUSPENDED, expires, reason, comment}}}`.
  - Revocation "typically" happens "within several days of discovery". — [Android: key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)
- **RKP and expiry [doc].** Devices launching with Android 16 support only Remote Key Provisioning (RKP). RKP certificates have short validity and must have expiry checked. Expired factory keys under root `SERIALNUMBER=f92009e853b6b045` remain trustworthy unless revoked. — [Android: key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)
- **Reference verifier [doc].** Google recommends its Kotlin verifier library, github.com/android/keyattestation. — [Android: key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)
- **Play Integrity without GMS [doc].** Intune lists the "Play integrity verdict" as unavailable without GMS, which confirms it depends on Google. — [Microsoft Learn: Intune without GMS](https://learn.microsoft.com/en-us/mem/intune/apps/manage-without-gms)

### Inferences
- **Mirroring the status list [unverified].** A small server job fetches `/attestation/status` and `/attestation/root` daily through the utility's approved outbound proxy (or by USB/one-way import in air-gapped sites). The job stores the files with a fetch timestamp and verifies against the local copy.
  - Define a policy for a stale list, for example warn if older than 7 days and still accept. The list is not signed beyond TLS, so record the fetch via TLS and hash it.
  - Pin roots in config, including the new ECDSA and ML-DSA roots, so the 2025/2026 rotations do not break enrolment.
- **Phone side [unverified].** Requesting a Key Attestation chain is a local Keystore operation. For RKP devices, the attestation keys themselves are provisioned by the device contacting Google's RKP backend periodically; that is OS-level, not app-level, and outside Birdseye's control.
- **Licensing of the mirror [unverified].** Whether mirroring the status list is allowed under Google's terms was not checked, but it is a public unauthenticated JSON endpoint designed for caching.

### Gaps
- Not verified: whether the android/keyattestation Kotlin library lets you inject a local status list and root set. Likely, but check its API.
- Not researched: how long RKP-provisioned attestation certificates stay valid on a device that is offline from Google for weeks.

---

## 5. Time, location and maps offline

### Takeaway
- **Location:** Use the platform `LocationManager` with `GPS_PROVIDER` (AOSP, no Play services). Do not use Play services' `FusedLocationProviderClient` in the on-prem build. On API 31+, `LocationManager.FUSED_PROVIDER` is available, but its behaviour on non-GMS devices is unverified.
- **Time:** Comes from GNSS fixes (`Location.getTime()`) and/or NTP pointed at the utility's NTP server.
- **Maps:** PMTiles generated on-prem from OSM extracts brought in by import.
- **Weather and imagery:** NWS data and satellite imagery should come in server-side only, through an approved outbound proxy or a one-way import, never from the phone.

### Cited Findings
- **Fused Location Provider [snippet].** It is part of Google Play services and runs only on GMS devices. Apps should fall back to the platform `LocationManager`, which is available on AOSP and GMS devices. — [Xamarin: Location services on Android](https://learn.microsoft.com/en-us/xamarin/android/platform/maps-and-location/location); [Zebra developer forum](https://developer.zebra.com/comment/49055)
- **Providers [snippet].** `GPS_PROVIDER` uses GNSS hardware and needs `ACCESS_FINE_LOCATION`. `NETWORK_PROVIDER` "may require a data connection". Since API 31, `FUSED_PROVIDER` is exposed through `LocationManager`. — [Android LocationManager reference](https://d.android.com/reference/android/location/LocationManager)

### Inferences
- **Network location [unverified].** On GMS phones, `NETWORK_PROVIDER` and fused location send Wi-Fi/cell scans to Google's location service. Using GPS-only avoids that, but gives slower first fixes.
- **A-GPS [unverified].** A-GPS (SUPL) assistance comes from the carrier or OEM, not the app. It is an OS/modem dependency the app cannot control and is generally accepted.
- **Time sources [unverified].** Use GNSS time from fixes for evidence timestamps, and record `elapsedRealtimeNanos` for monotonic ordering. The utility's NTP server is reachable via VPN/APN. Phones' NITZ (carrier time) is also local to the carrier, not Google.
- **Maps [unverified].** The planet/regional extract (Geofabrik US state extracts) is downloaded once and imported, and tiles are built with Planetiler or tilemaker into PMTiles. Do not use Google or Mapbox SDKs. MapLibre Native has no required online calls if it is given a local style, glyphs and sprites.
- **Weather and imagery feeds [unverified].** NWS `api.weather.gov` and NOAA radar are public US government feeds. Fetch them server-side through the customer-approved outbound proxy. This is an outbound pull of public data, not a hosted service. For air-gapped sites, degrade gracefully with no weather layer.

### Gaps
- No primary Android doc fetched on GNSS time or SUPL behaviour.
- NWS API terms and rate limits were not fetched in this pass.

---

## 6. Hidden outside calls in common Android libraries

### Takeaway
Anything under `com.google.android.gms`, `com.google.firebase` or `com.google.mlkit` (unbundled) can reach Google. In the on-prem flavor:
- Remove FCM, Crashlytics/Analytics, Play Integrity and the Fused Location Provider.
- Use only *bundled* ML Kit models (or none).
- Use MapLibre with local styles.
- Report crashes to the on-prem server (for example ACRA posting to an on-prem endpoint).

Verify with egress logging on a test device.

### Cited Findings
- **ML Kit [snippet].** Unbundled ML Kit models live in Google Play services and are "downloaded on demand"; inference fails until the download completes. Bundled models ship in the APK and work offline. Some APIs, such as document scanning and subject segmentation, are unbundled-only. — [ML Kit: installation paths](https://developers.google.com/ml-kit/tips/installation-paths)
- **Fused Location Provider [snippet].** It requires Play services (see section 5). — [Xamarin: Location services on Android](https://learn.microsoft.com/en-us/xamarin/android/platform/maps-and-location/location)
- **Intune features without GMS [doc].** Intune itself lists GMS-dependent features that disappear without GMS: Play Protect compliance, the Play Integrity verdict, and threat scan. — [Microsoft Learn: Intune without GMS](https://learn.microsoft.com/en-us/mem/intune/apps/manage-without-gms)

### Inferences
- **Libraries to audit [unverified].**
  - **Firebase.** Crashlytics, Analytics, Installations and Remote Config all call Google endpoints. Firebase Installations runs automatically when any Firebase SDK is initialised.
  - **Google Maps SDK and Places.**
  - **Play services auth, SafetyNet/Integrity, and in-app updates (Play Core).**
  - **OkHttp.** No outside calls by default.
  - **Coil/Glide.** These fetch only the URLs you give them.
  - **ExoPlayer/Media3.** No outside calls by default.
  - **Android System WebView.** It may update via Play, which is OS-level.
- **Enforcement [unverified].** Enforce in the build: a Gradle dependency guard that fails the on-prem flavor if any `com.google.firebase` or `com.google.android.gms:*` artifact appears, plus a network-security-config that disallows cleartext. Test on a device behind a firewall that allows only the utility's server, and watch for blocked DNS lookups.
- **OS-level traffic [unverified].** The OS itself (GMS phones) still talks to Google for updates, RKP, time and connectivity checks. That is the device platform, not Birdseye, and is out of scope unless the utility buys AOSP devices.

### Gaps
- Not fetched: Crashlytics or Firebase Installations docs confirming exact endpoints, and Google's MapLibre/Maps SDK telemetry docs.
- Not covered: ACRA or Sentry (self-hosted) documentation.

---

## Summary table: outside dependency → verdict → on-prem alternative

All verdicts below are my own reasoning from the findings above.

| Current dependency | Acceptable under "no outside server-side service"? | Local alternative |
|---|---|---|
| FCM content-free pushes | Avoid. FCM is a Google-hosted service. | SSE or WebSocket from the shift foreground service to the on-prem server. Off shift: sync on open or poll. Optional: self-hosted ntfy/UnifiedPush. |
| Play Integrity | Drop. It requires Google servers. | Key Attestation fields (boot state, patch level, app signature), checked on-prem. MDM compliance. |
| Key Attestation + Google revocation list | Keep. Verification is local. | Mirror the `/attestation/status` and `/attestation/root` JSON via the approved proxy or import, and pin the roots. |
| Managed Google Play private app | Optional. It is a Google-hosted channel. | MDM LOB APK push, self-hosted F-Droid repo, or in-app updater from the on-prem server. |
| Keycloak + DPoP | Keep. Fully on-prem. | Optional mTLS device certificates (`installKeyPair()` via MDM). |
| Certificate pinning | Keep. | Pin the utility's own CA or SPKI, with a backup pin. |
| PMTiles | Keep. | Build from an imported OSM extract on-prem. |
| NWS and imagery downloads | Acceptable only server-side via an approved outbound proxy, or a one-way import. | Phones never call outside. |
| Fused location, Crashlytics, unbundled ML Kit | Avoid in the on-prem flavor. | `LocationManager` `GPS_PROVIDER`, on-prem crash reporting, bundled models. |
| Network path | Any of: DMZ reverse proxy (baseline), the utility's mobile VPN, Headscale/WireGuard, or a carrier private APN / FirstNet. | Carrier networks are carrier services, which utilities already use. |
