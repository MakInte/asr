# Idea 10: Safety check-in (lone-worker safety)

Desk research for idea 10 in [feature-list.md](../feature-list.md) and its open question: "Does the pilot customer want lone-worker safety (idea 10)? It changes the legal and notice work." US only, per [ADR-0001](../adr/0001-us-only-english-pilot.md). Written 2026-12-14.

Markers: **[V]** confirmed in the linked primary source or the statute text. **[U]** unverified: from a secondary source, a summary, or our inference. Legal findings are written as questions for counsel. Nothing here is legal advice.

---

## Summary

- **No US rule requires a lone-worker app.** OSHA has no general lone-worker standard. The electric-utility rules handle the worst risks by requiring a second person, not by monitoring one person. So regulatory demand is indirect: it comes from the general duty to protect workers, from utility safety programs, and from customers who already buy this. [V for the two-person rules; U for "no general standard"]
- **The people who work alone are the ones our app targets.** Storm-damage assessors, patrollers and troubleshooters often work alone. A check-in feature fits them. [U]
- **The market already has mature products.** Blackline, SafetyLine, Ok Alone and others sell timed check-ins, man-down (no motion), fall detection, SOS, 24/7 monitoring centres and satellite fallback. We would be a weaker version of a product the customer may already own. [V for features as vendors describe them]
- **The feature breaks three rules we already set.** Our design keeps location on the phone and never uploads the trail by itself, has the server never start anything, and has Pause stop location. A check-in that escalates must send location to a supervisor without a Report, and must make a decision about what happens during a pause. [V, from our own docs]
- **State notice laws apply, but most are about notice, not bans.** Connecticut (amended, in force 2026-10-01), New York §52-c, Delaware, New Jersey's vehicle-tracking law and Maine's 2026 law need written notice, and some need acknowledgment. California's CCPA treats precise location as sensitive personal information. California's 2026 surveillance laws restrict bathrooms and AI emotion/neural tools, not location. No US state we found bans GPS tracking of on-duty workers who have notice. [V for statute text where linked; U for Maine details]
- **The largest risk is liability, not privacy.** If we market it as a safety feature and it fails (dead battery, no signal, Doze, a missed escalation), a court may ask whether we took on a duty of care. Vendors handle this with contract terms saying "not a replacement for emergency services" and "no monitoring is error-free", and by making the customer responsible for its escalation procedures. [V for Ok Alone's terms; U for how a US court would apply it to us]
- **Recommendation: keep it out of the pilot.** If the pilot customer insists, ship only a **worker-started check-in timer with a server-side dead-man timer**, opt-in, no fall or motion detection, no automatic location sharing except at escalation, and contract language that it supplements, never replaces, the customer's own safety plan. Details in §6.

---

## 1. Context: what we have already decided

| Existing rule | Source | Conflict with idea 10 |
|---|---|---|
| Trail is shift-bounded, "never uploaded by itself", sliced only onto a Report | [10-android-security.md](../android-research/10-android-security.md) STRIDE row "Trail used for off-shift tracking" | Escalation must send a location to the server and a supervisor with no Report |
| `ACCESS_BACKGROUND_LOCATION` is not declared; CI fails if it appears | same table | Fine while the foreground service runs; the check-in only works during a shift |
| Pause stops mic **and** location; admins can't disable Pause | 10-android-security.md §5.2 item 3 | A worker who pauses can't be watched. Is a paused worker still covered? |
| What the server sees about pauses is a per-org legal decision; default is "listening unavailable" with no reason | 10-android-security.md §5.2 item 3; [12-reconciliation.md](../android-research/12-reconciliation.md) open question 6 | A missed check-in during a pause reveals the pause to a supervisor |
| No remote start: server can only pause, end shift, wipe, sync, tighten config | 10-android-security.md §5.2 item 2 | A supervisor "ping" must not start the mic. Fine if it only plays an earcon |
| G5.0 legal gate covers the location notice, trail retention and "whether a manager can see a pause" | [13-implementation-plan.md](../android-research/13-implementation-plan.md) G5.0 | Idea 10 adds a new notice, a new data flow and a new retention item to G5.0 |
| "What your manager can see" page and a per-shift privacy log | 10-android-security.md §5.2 item 5 | Escalations and check-ins must appear in both |

---

## 2. Regulatory demand

### 2.1 Federal OSHA, electric utility work

| Rule | What it says | Effect on idea 10 | |
|---|---|---|---|
| [29 CFR 1910.269(l)(2)(i)](https://www.osha.gov/laws-regs/regulations/standardnumber/1910/1910.269) | "at least two employees shall be present" for listed work, including lines energized above 600 V | The highest-risk work is never solo. A lone-worker feature is for other tasks | [V] |
| 1910.269(l)(2)(ii) | Exceptions: routine switching where the employer shows it is safe; live-line tool work out of reach; "Emergency repairs to the extent necessary to safeguard the general public" | Storm emergency repairs can be solo. This is the scenario the app is built for | [V] |
| [29 CFR 1926.960](https://www.osha.gov/laws-regs/regulations/standardnumber/1926/1926.960) (construction, Subpart V) | Same two-person rule and exceptions for construction work | Same | [V] wording; paragraph number to re-check against [eCFR](https://www.ecfr.gov/current/title-29/subtitle-B/chapter-XVII/part-1926/subpart-V/section-1926.960) |
| [1910.269(b)(1)(i)](https://www.osha.gov/laws-regs/regulations/standardnumber/1910/1910.269) | Field work with two or more employees: "at least two trained persons shall be available" (first aid) | Applies to crews, not lone workers | [V] |
| 1910.269(b)(1)(ii) | Fixed work locations: each employee exposed to shock "can be reached within 4 minutes by a trained person" | Shows OSHA thinks in minutes for shock response. A check-in timer measured in tens of minutes won't meet any 4-minute expectation | [V] |
| 1910.269(e)(7) | Enclosed spaces: "an attendant with first-aid training shall be immediately available outside" | Attendant rule, not monitoring. An app can't replace the attendant | [V] |
| 1910.269(t)(3) (manholes and vaults) | Attendant rules | Not read; the OSHA page truncated before (t) | [U] |
| OSH Act general duty clause | No lone-worker standard; employers must address recognised hazards | The only general hook for lone-worker measures | [U] no OSHA lone-worker letter found. A 2001 letter on underground work says Subpart S applies "even when there is only one worker underground" ([OSHA](https://osha.prod.pace.dol.gov/laws-regs/standardinterpretations/2001-05-03-1)) |

Questions for counsel and the customer's safety lead:
1. Does the customer's safety program already set a check-in rule for solo storm assessors and troubleshooters? If so, what interval, and by radio, phone or a product?
2. If the app offers a check-in timer, does the customer then rely on it for compliance? If yes, the customer will expect us to meet their audit needs (timestamped log of check-ins, misses and escalations; Geotab recommends this for OSHA inspections [U: vendor blog, [Geotab](https://www.geotab.com/blog/lone-worker-safety-utility-fleets/)]).

### 2.2 State rules, standards

| Item | Finding | |
|---|---|---|
| State lone-worker rules for utilities | None found in US states. Lone-worker regulations are a Canadian provincial pattern, which is why most vendors are Canadian | [U] (search found none; not exhaustive) |
| State OSHA plans (e.g. Cal/OSHA) | Adopt the same two-person rule ([Cal/OSHA corrections doc](https://www.dir.ca.gov/oshsb/documents/Electric-Power-Generation-Transmission-and-Distribution-Electrical-Protective-Equipment-Final-Rule-Corrections-dr1.pdf)) | [U] |
| ANSI/ASSP, NFPA 70E | No US consensus standard on lone-worker monitoring found. NFPA 70E covers electrical work practices, not check-ins. Canada has CSA Z1210 | [U] |

### 2.3 What utilities use today

| Product | Form | Check-in timer | Man-down / fall | Escalation | Offline | |
|---|---|---|---|---|---|---|
| [Blackline G7/G8](https://www.blacklinesafety.com/safety-solutions/lone-worker) | Dedicated wearable, plus Loner Mobile app | "missed check-ins" | Fall detection; no-motion "person-down" | Alerts to Blackline Live monitoring team; two-way voice; customer's own protocol | Optional satellite (G7x + G7 Bridge, North America) ([brochure](https://blacklinesafety.com/brochure-g7-lone-worker)) | [V] vendor page |
| [SafetyLine](https://safetylineloneworker.com/benefits/check-in-timers) | Phone app, web | "5 minutes or 4 hours", by role or task | Motion features (no detail) | Reminders to worker, then "designated monitors can be notified"; order set by the org. App Store listing says it "begins to call for help" ([App Store](https://apps.apple.com/ca/app/safetyline/id483249071)) | Not stated | [V] vendor page |
| [Ok Alone](https://apps.apple.com/app/id777464303) (Peoplesafe) | Phone app | Automated countdown; check in by app, SMS or call; high-risk check-ins shorten the interval | No-motion man-down; fall detection "available on request" in a 2025 note | Supervisor dashboard, critical notifications; optional monitoring centre (terms below) | Not stated; warns "continuous use of GPS will dramatically reduce your battery life" | [V] listing |
| Geotab IOX Satellite | Vehicle | n/a | n/a | In-vehicle emergency trigger; location every 15 min | Satellite ([Geotab](https://www.geotab.com/blog/lone-worker-safety-utility-fleets/)) | [U] vendor blog |

What this tells us:
- The common core is **timer, reminder to the worker, then escalation to a named monitor**. Fall detection is a premium feature, and on phones it is weak.
- Phone accelerometer fall detection trades missed falls against false alarms and costs battery ([Sensors 2014](https://www.ncbi.nlm.nih.gov/pmc/articles/PMC4239945/)). [V for the study; U for current phones]
- Serious buyers add a monitoring centre and satellite. A phone app alone is the entry tier.

---

## 3. US employee location-tracking law the feature triggers

### 3.1 State laws

| State | Law | Covers location? | What it needs | Penalty | |
|---|---|---|---|---|---|
| Connecticut | [Conn. Gen. Stat. §31-48d as amended by PA 26-73](https://prdext2.cga.ct.gov/2026/act/Pa/pdf/2026PA-00073-R00SB-00472-PA.PDF), in force 2026-10-01 | "Electronic monitoring" means collecting information "on an employer's premises" by any means other than direct observation, incl. radio and electromagnetic systems. Location in the field is **off** premises | Prior written notice of the types of monitoring "and the specific locations on the employer's premises"; posting; a plain-language statement to new hires from 2026-10-01. Location disclosure is waived "for security and employee safety purposes" | $500 / $1,000 / $3,000 | [V] |
| New York | [Civil Rights Law §52-c](https://www.nysenate.gov/legislation/laws/CVR/52-C*2) | Lists telephone, email and internet use, "by any electronic device or system". GPS not named | Written notice on hiring, acknowledged in writing or electronically; posting | $500 / $1,000 / $3,000 (AG) | [V] text; coverage of GPS [U] |
| Delaware | [19 Del. C. §705](https://delcode.delaware.gov/title19/c007/sc01/index.html) | Telephone, email, internet only. GPS not named | Daily electronic notice, or one-time notice acknowledged | $100 per violation | [V] |
| New Jersey | [N.J.S.A. 34:6B-22](https://law.justia.com/codes/new-jersey/title-34/section-34-6b-22/) (P.L. 2021, c.449, in force 2022-04-18) | Tracking devices in **vehicles** an employee drives, company or personal | Prior written notice | Up to $1,000 first, $2,500 after | [U] (law firm summaries: [Jackson Lewis](https://www.jacksonlewis.com/insights/new-jersey-notice-employees-required-using-tracking-devices-vehicles-used-employees)); whether a phone in a truck is a "tracking device ... for the sole purpose of tracking" is a question |
| Maine | H.P. 25 / L.D. 61 ([NatLawReview](https://natlawreview.com/article/maine-enacts-law-requiring-employers-notify-employees-about-surveillance-tools)) | Broad "surveillance"; exempts GPS on company vehicles | Notice to applicants; written notice at least yearly; consent before installing tools on personal devices | $100–$500 per violation | [U] date and text not checked |
| California | [Penal Code §637.7](https://codes.findlaw.com/ca/penal-code/pen-sect-637-7/) | "Electronic tracking device" means a device "attached to a vehicle or other movable thing" | Bans tracking a person with one, except with consent of the vehicle's owner or lessee | Misdemeanour | [V] text. Does an app on an employer-issued phone count? Question for counsel |
| Texas | [Penal Code §16.06](https://codes.findlaw.com/tx/penal-code/penal-sect-16-06/) | Installing a tracking device "on a motor vehicle owned or leased by another" | Defence: consent of owner or lessee | Class A misdemeanour | [V] text (FindLaw copy). Not triggered by an app on a phone the worker carries [U] |
| California | CCPA / CPRA | Precise geolocation is sensitive personal information; employee data in scope since 2023 ([Morgan Lewis](https://www.morganlewis.com/pubs/2022/10/california-consumer-privacy-act-employee-and-b2b-exemptions-expire-january-1-2023)) | Notice at collection; right to limit unless use is limited to §7027(m) purposes, which include "To ensure the physical safety of natural persons" when "reasonably necessary and proportionate" ([11 CCR §7027](https://law.cornell.edu/regulations/california/11-CCR-7027)) | CPPA / AG | [V] reg text; whether a safety check-in fits (m)(4) is for counsel (the reg's example is disclosure to police) |
| California | CPPA 2025 regs (approved 2025-09-23, effective 2026-01-01) ([CPPA](https://www.cppa.ca.gov/announcements/2025/20250923.html)) | Risk assessment needed for "Processing sensitive personal information" and for ADMT used in "significant decisions" incl. employment; ADMT duties from 2027 ([Skadden](https://www.skadden.com/insights/publications/2025/10/california-finalizes-cppa-regulations): 2027-04-01) | A risk assessment for precise location of employees; ADMT rules only if escalations feed discipline | — | [U] dates differ across sources (Jan vs Apr 2027) |
| California | AB 1331 (signed 2026-09-30; effective 2027-01-01) and AB 1883 ([Governor](https://www.gov.ca.gov/2026/09/30/californias-nation-leading-ai-framework-just-got-stronger-governor-newsom-signs-more-first-in-the-nation-worker-protections-and-more/); [Ogletree](https://ogletree.com/insights-resources/blog-posts/california-governor-signs-3-bills-targeting-ai-and-workplace-surveillance/)) | AB 1331: no surveillance tools in workplace bathrooms; workers may leave devices behind. AB 1883: bans AI tools that infer emotion or collect neural data; lists geolocation among "workplace surveillance tools"; allows use to "ensure safety" | Our check-in must not penalise a worker who leaves the phone outside a bathroom. Don't infer emotional state from voice | Up to $500 per violation | Signing [V]; scope [U] (sources disagree on whether breakrooms survived) |
| California | AB 1221 (notice before surveillance tools) | Died in 2026 ([CalMatters](https://calmatters.digitaldemocracy.org/bills/ca_202520260ab1221)); SB 238 did not advance ([MultiState](https://www.multistate.us/insider/2026/9/21/state-ai-employment-laws-address-monitoring-hiring-and-bias-concerns)) | — | — | [U] |
| Others pending | MN SF 4686, WA HB 2144, MI SB 1077 (consent), NJ A 4981 (off-duty), VT HB 262, MA S 35 | All died in committee in 2026 per [MultiState](https://www.multistate.us/insider/2026/9/21/state-ai-employment-laws-address-monitoring-hiring-and-bias-concerns) | Watch for 2027 reintroduction | — | [U] |
| Illinois | No general monitoring-notice law found. BIPA is the relevant risk, and only for voiceprints | — | — | — | [U] |

### 3.2 Labour law

| Item | Finding | |
|---|---|---|
| NLRB GC 23-02 (electronic surveillance and algorithmic management) | Rescinded by GC 25-05 on 2025-02-14 ([NLRB](https://www.nlrb.gov/news-outreach/news-story/gc-25-05-rescission-of-certain-general-counsel-memoranda)) | [V] |
| Duty to bargain | Hidden cameras are a mandatory subject of bargaining (*Colgate-Palmolive*, 323 NLRB 515 (1997); reaffirmed in *National Steel*, upheld by the 7th Cir.) ([FindLaw summary](https://corporate.findlaw.com/human-resources/nlrb-rules-employers-must-bargain-over-placement-and-use-of.html); [7th Cir.](https://law.justia.com/cases/federal/appellate-courts/F3/324/928/577225/)) | [V] holding; extension to GPS check-ins [U] |
| Practical point | Utility line crews are often IBEW members. A new monitoring feature that can lead to discipline will likely need to go through the union | [U] |

### 3.3 Off-duty tracking

- Our design already bounds collection to a shift and lets Pause stop location (§1). That is the main defence against off-duty tracking claims.
- Maine bars audiovisual monitoring in a worker's home or personal vehicle unless the job needs it; California AB 1331 covers bathrooms. [U]
- If the check-in timer outlives the shift (a worker forgets "Stop shift"), the max-shift auto-end (12 h default, 16 h cap) must also cancel any armed check-in.

### 3.4 Questions for counsel

1. Does a phone app that reports location only when a check-in is missed count as "electronic monitoring" under CT §31-48d (off-premises), NY §52-c ("any electronic device or system") and NJ §34:6B-22 (phone in a vehicle)? Should we write one notice that satisfies the strictest of them anyway?
2. Is California Penal Code §637.7 relevant to an app on an employer-issued phone? Does it matter if the phone is the worker's own (BYOD)?
3. Does a safety-only use of precise location fit 11 CCR §7027(m)(4), so no right-to-limit notice is needed? Do we still need a CPPA risk assessment?
4. Should the escalation log be usable for discipline? If not, can we say so in the notice and enforce it by design (no export to HR, short retention)?
5. Is this a mandatory subject of bargaining for a unionised customer? Who carries that, us or the customer?
6. If a worker pauses, must the check-in also stop? If it stops, must the notice say the feature doesn't cover pauses?
7. Does marketing it as "safety" create a duty of care for us (see §5)?

---

## 4. Design implications

### 4.1 Notice and opt-in

| Element | Proposal | Why |
|---|---|---|
| Separate notice | A second notice screen, versioned, recorded by `ConsentRecorder`, shown only when an admin enables the feature for the org and the worker turns it on | Feature list says "its own notice"; consent receipts (idea 27) |
| Two opt-ins | Org opt-in (admin, with legal sign-off recorded) **and** worker opt-in per shift or per job | Pilot is small; per-worker opt-in avoids forcing tracking on people who didn't ask |
| Plain text | Draft: "When you start a safety timer, the app checks that you answer before it ends. If you don't answer, it sends your name and your last known location to [supervisor names]. It does this only while the timer runs. It does not track you at other times. This is an extra check. It does not replace your crew's safety plan, your radio, or 911." | Short sentences; states what, when, who, and the limit |
| Acknowledgment | Tap to acknowledge, stored with version and time; exportable | NY §52-c and DE §705 accept electronic acknowledgment [V] |
| "What your manager can see" | Add: check-ins started, missed, answered, escalations, and the location sent with each escalation | Existing page (10-android-security §5.2 item 5) |

### 4.2 Who sees what, retention

| Data | Who | Retention (proposal, for G5.0) |
|---|---|---|
| Timer started / answered | Worker's privacy log only. Server gets start time and deadline so it can run the dead-man timer | Deadline record deleted when answered, or at shift end |
| Missed check-in, no escalation yet | Worker only | Same |
| Escalation | Named supervisors for that org; worker sees that it was sent | 30–90 days for incident review, then delete; legal hold possible (idea 28) |
| Location in an escalation | Single last-known fix with accuracy and age; **not** the trail | Same as escalation |
| Location while paused | None. If paused, the escalation says "paused at HH:MM" only if counsel allows (§3.4 Q6) | — |

### 4.3 False alarms

- The trigger "silent and stationary" in the feature list is weak. A worker writing notes in a truck is silent and still. Use a **timer the worker sets**, not inferred inactivity, in the first version.
- Before escalating: earcon, then TTS "Safety check. Say 'I'm OK' or tap." Repeat once with a stronger earcon and vibration. Then escalate. Ok Alone's added "2-second hold" for panic shows false alarms are a known problem [V, listing].
- Answering must work with one tap on the lock screen and by voice. Voice uses the existing keyword spotter, not a new recording.
- Supervisors need a "cancel, worker is OK" action, and every cancel goes into the log.

### 4.4 Offline behaviour

This is the hard part. A phone with no signal can't call anyone.

| Failure | Phone-side escalation | Server-side dead-man timer |
|---|---|---|
| No signal at escalation | Fails | Works: server escalates when the deadline passes without an answer |
| Phone dead, smashed or killed by the OEM | Fails | Works |
| No signal when the timer is started | — | Fails: server never armed. Phone must say "Safety timer not active, no signal" and not pretend |
| Worker answered but couldn't upload the answer | — | False alarm. Server must label it "no contact" not "emergency" |

- **Escalation must never depend on the phone being online at the moment of trouble.** Use a server-side deadline that the phone arms and the worker's answer disarms. This is the "missed check-in" model the vendors use. [U: inferred from vendor descriptions]
- SMS fallback from the phone is possible only under Google Play's "Physical safety/emergency alerts" `SEND_SMS` exception, which Google must approve; there is no exception for enterprise apps ([Play policy](https://support.google.com/googleplay/android-developer/answer/10208820)). [V] Out of scope for the pilot.
- Satellite (Android 15+ satellite SOS, or a vehicle unit) is out of scope. Say so in the notice.

### 4.5 Product liability and how vendors disclaim it

| Point | Finding | |
|---|---|---|
| Vendor contract terms | Ok Alone (Peoplesafe): the service supports emergency teams but "is NOT a replacement for them"; "no form of monitoring is error-free"; not liable for network outages or user location switched off; "the writing of accurate and effective escalation procedures, remains with You"; "as is"; covenant not to sue for certain losses ([terms](https://www.okaloneworker.com/work-alone-monitoring-terms/), §§10, 11, 24.3, 24.4, 26.4) | [V] |
| Negligent undertaking | Restatement (Second) of Torts §324A: someone who undertakes to protect a third person can be liable if negligent performance increases the risk, if they took over a duty owed by another, or if harm results from reliance (quoted in e.g. [Artiglio v. Corning, Cal. 1998](https://scocal.stanford.edu/opinion/artiglio-v-corning-inc-31894)) | [V] that courts quote it; application to us [U] |
| What raises our risk | Calling it a "safety device" or "man-down"; letting the customer drop its radio check or buddy system because of the app; silent failures | [U] |
| What lowers it | Call it a "check-in timer", not safety monitoring; contract says the customer keeps its own procedures; app shows clearly when it is **not** armed; tested and logged escalation path; no fall detection claims | [U] |

Questions for counsel:
1. Does our master agreement need an Ok Alone-style "not a replacement for emergency services" clause and a customer responsibility for escalation procedures?
2. Is a click-through on the worker's phone needed too, given the worker isn't party to the contract?
3. Does any state regulate "personal emergency response systems" in a way that could catch this? [U, not researched]

---

## 5. Risks in one table

| Risk | Size | Mitigation |
|---|---|---|
| Customer relies on it and it fails | High | Supplement-only wording; server dead-man; visible "not armed" state; contract terms |
| New location flow breaks the "trail never uploaded alone" promise | Medium | Send one fix only at escalation; no trail; record in privacy log |
| Reveals pauses to supervisors | Medium | Check-in stops on pause unless counsel decides otherwise |
| False alarms annoy supervisors, workers turn it off | Medium | Worker-set timers, two prompts, easy voice answer |
| State notice law missed | Low–Medium | One notice that meets CT, NY, DE, NJ, ME at once; acknowledgment stored |
| Union grievance | Medium (customer-specific) | Opt-in; no discipline use; give the customer bargaining material |
| Battery (GPS on for the timer) | Low | Use the existing shift location, no extra fixes until escalation |

---

## 6. Recommendation

**Out of the pilot.** Reasons:
1. No rule requires it, and the two-person rule already covers the worst electrical work. [V]
2. The pilot customer may already run Blackline, SafetyLine or Ok Alone, or a radio check. Ask first.
3. It adds a new notice, a new data flow, a new G5.0 item and a liability question, during M5 when G5.0 is already the gate for the rollout.
4. A phone-only, cellular-only check-in is the weakest tier of a mature market.

**If the pilot customer asks for it, the minimum safe version is:**

| In | Out |
|---|---|
| Worker-started timer for a job ("Safety timer 30 minutes"), by voice or tap | Inferred "silent and stationary" trigger |
| Earcon + TTS prompt, then a second prompt, then escalation | Fall detection, no-motion man-down |
| Server-side dead-man deadline, armed on start, disarmed on answer | Phone-side SMS or calls |
| Escalation to named supervisors by push and email, with one last-known fix | Live trail or live map for supervisors |
| Clear "Timer not active" when it can't arm | Monitoring centre, satellite |
| Stops on Pause and on shift end | Any use of escalation data for discipline |
| Separate versioned notice, org and worker opt-in, entries in the privacy log and "What your manager can see" | Marketing as a "safety device" |
| Contract clause: supplements the customer's plan, not a replacement for emergency services | — |

Before building even this, get answers to §3.4 questions 1, 4, 6 and 7, and §4.5 question 1, as part of G5.0.

A better near-term option: **integrate instead of build.** If the customer already uses a lone-worker product, a webhook (idea 35) can post a hazard Report to it. That gives the safety value without us owning the escalation.

---

## Sources

Primary: [29 CFR 1910.269](https://www.osha.gov/laws-regs/regulations/standardnumber/1910/1910.269) · [29 CFR 1926.960](https://www.osha.gov/laws-regs/regulations/standardnumber/1926/1926.960) · [OSHA 2001 Subpart S letter](https://osha.prod.pace.dol.gov/laws-regs/standardinterpretations/2001-05-03-1) · [CT PA 26-73](https://prdext2.cga.ct.gov/2026/act/Pa/pdf/2026PA-00073-R00SB-00472-PA.PDF) · [NY CVR §52-c](https://www.nysenate.gov/legislation/laws/CVR/52-C*2) · [19 Del. C. §705](https://delcode.delaware.gov/title19/c007/sc01/index.html) · [N.J.S.A. 34:6B-22](https://law.justia.com/codes/new-jersey/title-34/section-34-6b-22/) · [Cal. Penal §637.7](https://codes.findlaw.com/ca/penal-code/pen-sect-637-7/) · [Tex. Penal §16.06](https://codes.findlaw.com/tx/penal-code/penal-sect-16-06/) · [11 CCR §7027](https://law.cornell.edu/regulations/california/11-CCR-7027) · [CPPA 2025-09-23](https://www.cppa.ca.gov/announcements/2025/20250923.html) · [CA Governor 2026-09-30](https://www.gov.ca.gov/2026/09/30/californias-nation-leading-ai-framework-just-got-stronger-governor-newsom-signs-more-first-in-the-nation-worker-protections-and-more/) · [NLRB GC 25-05](https://www.nlrb.gov/news-outreach/news-story/gc-25-05-rescission-of-certain-general-counsel-memoranda) · [Google Play SMS policy](https://support.google.com/googleplay/android-developer/answer/10208820) · [Ok Alone terms](https://www.okaloneworker.com/work-alone-monitoring-terms/)

Vendor and secondary: [Blackline lone worker](https://www.blacklinesafety.com/safety-solutions/lone-worker) · [SafetyLine timers](https://safetylineloneworker.com/benefits/check-in-timers) · [Ok Alone App Store](https://apps.apple.com/app/id777464303) · [Geotab](https://www.geotab.com/blog/lone-worker-safety-utility-fleets/) · [Ogletree on CA bills](https://ogletree.com/insights-resources/blog-posts/california-governor-signs-3-bills-targeting-ai-and-workplace-surveillance/) · [Skadden on CPPA regs](https://www.skadden.com/insights/publications/2025/10/california-finalizes-cppa-regulations) · [MultiState 2026 roundup](https://www.multistate.us/insider/2026/9/21/state-ai-employment-laws-address-monitoring-hiring-and-bias-concerns) · [NatLawReview on Maine](https://natlawreview.com/article/maine-enacts-law-requiring-employers-notify-employees-about-surveillance-tools) · [Jackson Lewis on NJ](https://www.jacksonlewis.com/insights/new-jersey-notice-employees-required-using-tracking-devices-vehicles-used-employees) · [Colgate-Palmolive summary](https://corporate.findlaw.com/human-resources/nlrb-rules-employers-must-bargain-over-placement-and-use-of.html) · [Sensors 2014 fall detection](https://www.ncbi.nlm.nih.gov/pmc/articles/PMC4239945/)
