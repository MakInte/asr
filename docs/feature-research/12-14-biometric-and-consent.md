# Ideas 12 and 14: biometric law and all-party consent

Desk research for [feature-list.md](../feature-list.md) Part 2, ideas 12 ("Per-device wake-word tuning") and 14 ("Bystander-safe capture"), and the open question "Do any ideas conflict with ADR-0001?". Researched 2026-12-14.

**This is not legal advice.** Each finding is written as a question to put to counsel, with our proposed answer. The final section is a ready-to-send list for gate G5.0 ([13-implementation-plan.md](../android-research/13-implementation-plan.md), G5.0).

Marks:
- **[V]**: we read the statute text, the court opinion or the official docket ourselves.
- **[V-secondary]**: confirmed from a reputable law firm, court reporter or bar publication, not the primary text.
- **[U]**: not confirmed. Counsel should check it.

---

## Summary

1. **Idea 12 can stay outside every biometric law we checked, if it is built one way.** Every regime turns on data that *can identify a person*. Courts read BIPA the same way: a "voiceprint" must be *capable* of identifying someone, even if it never is used to ([Zellmer v. Meta, 9th Cir. 2024](https://www.courthousenews.com/wp-content/uploads/2026/06/delgado-v-meta-unsealed-summary-judgment-order.pdf), as quoted in Delgado) [V]. A handful of per-keyword thresholds, computed on the phone and with the enrolment audio thrown away at once, cannot identify anyone. The risk comes back if we keep the enrolment audio, upload it, store any speaker embedding, or adapt model weights to one voice.
2. **Texas CUBI is the odd one out.** It lists "voiceprint" with no "used to identify" qualifier and no definition ([Bus. & Com. Code §503.001](https://texas.public.law/statutes/tex._bus._and_com._code_section_503.001)) [V]. Courts have not read it, and the Texas AG enforces it aggressively. Counsel should confirm that thresholds are not a "voiceprint" there.
3. **The case law shows what turns voice data into a voiceprint:** linking the voice to an account or name, plus the technical ability to match it. Meta lost summary judgment in May 2026 because its voice data sat next to account IDs and in-house speaker-ID technology ([Delgado v. Meta, N.D. Cal. 3:23-cv-04181](https://www.courthousenews.com/wp-content/uploads/2026/06/delgado-v-meta-unsealed-summary-judgment-order.pdf)) [V]. Otter's BIPA claims survived because it tags speakers by name and recognises them later ([idtechwire, Aug. 2026](https://idtechwire.com/otter-ai-must-face-voiceprint-claims-under-illinois-biometric-law/)) [V-secondary]. McDonald's got out by showing its drive-thru AI was *speech* recognition, not *speaker* recognition ([Jones Day](https://www.jonesday.com/en/practices/experience/2023/07/mcdonalds-obtains-dismissal-after-moving-for-summary-judgment-on-bipa-claims)) [V-secondary].
4. **Idea 14 lowers all-party-consent exposure only a little, and only if it acts before audio is saved.** All-party laws punish the act of *recording*. Trimming after the fact does not undo it, though it does cut retention, disclosure and use. Bigger wins come from notice: audible cues and visible, unconcealed recording defeat "secret" (MA), satisfy "knowledge" (MT), count as an announcement (WA), and make "may reasonably expect … recorded" true (CA §632(c)) [V].
5. **Idea 14's real value is in one-party states too.** A worker who is not a party to a nearby private conversation (two homeowners talking) cannot consent for them anywhere, including under the federal Wiretap Act ([18 U.S.C. §2511(2)(d)](https://www.govinfo.gov/content/pkg/USCODE-2021-title18/html/USCODE-2021-title18-partI-chap119-sec2511.htm)) [V-secondary]. Dropping far-field speech is the right answer to that case.
6. **Idea 14 is not biometric processing if it uses level and direction only.** Those are measures of *where* sound came from, not of *who* spoke. It becomes biometric if it compares voices against the worker's voice. The Alexa case let a claim proceed for a non-enrolled person whose voice was compared to an enrolled user's ([Wilcosky v. Amazon, N.D. Ill. 2023](https://blogs.duanemorris.com/classactiondefense/2023/11/04/illinois-federal-court-allows-amazon-alexa-privacy-class-action-to-proceed/)) [V-secondary].
7. **Neither idea conflicts with ADR-0001 as written in this document.** Both conflict if built the easy way (12 with a speaker embedding, 14 with "is this the worker's voice?"). We propose adding a one-line definition of "speaker identification" to ADR-0001 so the line is explicit (§5).
8. **A finding outside the two ideas:** Delgado's reasoning also applies to our *ordinary* recordings, which are tied to a worker account. Our risk stays low only while the server has no speaker-embedding capability. The legacy `vrec` WeSpeaker model ([01-red-team.md §5.2](../android-research/01-red-team.md)) must not ship to the pilot server. Counsel should hear this.

---

## 1. What the products would actually do

| | Idea 12: per-device wake-word tuning | Idea 14: bystander-safe capture |
|---|---|---|
| Input | About 30 s of the worker saying the wake and end phrases at shift setup | Live mic frames during Recording |
| Processing | Run the existing sherpa-onnx KWS model on the enrolment audio and pick a trigger threshold and boosting score per keyword. sherpa-onnx exposes exactly these two scalars per keyword ([03-android-and-wake-word.md](../android-research/03-android-and-wake-word.md), [sherpa-onnx KWS docs](https://k2-fsa.github.io/sherpa/onnx/kws/index.html)) | Per-frame level and inter-mic level/phase difference, giving a coarse "near-field / far-field" and direction label |
| Output | A few floats per keyword, per device | A per-segment flag: near, far, or unsure |
| Kept | The floats only | The flag, and trimmed or flagged audio under the normal Session rules |
| Never | Enrolment audio after processing, embeddings, model weight changes, upload of any of these | Any comparison with a stored voice, any cross-clip linking of voices, any per-person label |

All findings below assume the "Never" row holds. Counsel's answers should be read as conditional on it.

---

## 2. Idea 12: is a tuned threshold a "biometric identifier"?

### 2.1 Statute by statute

| Law | Covers voice how | "Must identify" test in the text? | Excludes plain recordings? | Covers employees? | Enforcement | Thresholds-only design falls outside? |
|---|---|---|---|---|---|---|
| **Illinois BIPA**, 740 ILCS 14/10 | "voiceprint" listed; undefined | Not in the identifier definition. "Biometric information" is information "based on" an identifier "used to identify an individual" [V] (statute quoted in [Delgado](https://www.courthousenews.com/wp-content/uploads/2026/06/delgado-v-meta-unsealed-summary-judgment-order.pdf)) | Not expressly. Courts and the Illinois AG say a voiceprint is more than a recording, but have not drawn the line (Delgado, p. 10–11) [V] | Yes | Private right of action. After the 2024 amendment, one recovery per person per collection method, and e-signature counts as a written release ([Seyfarth](https://seyfarth.com/news-insights/bipa-legislative-update-governor-pritzker-signs-amendment-limiting-damages-to-a-single-recovery-1.html)) [V-secondary]. No 2025–26 amendment enacted; HB 2838 and SB 3122 pending ([ILGA HB2838](https://ilga.gov/ftp/legislation/104/BillStatus/HTML/10400HB2838.html), [SB3122](https://my.ilga.gov/ftp/legislation/104/BillStatus/HTML/10400SB3122.html)) [V-secondary] | **Likely yes.** Courts require data *capable* of identifying (§2.2) |
| **Texas CUBI**, Bus. & Com. Code §503.001 | "voiceprint" listed; undefined | **No** [V] ([text](https://texas.public.law/statutes/tex._bus._and_com._code_section_503.001)) | No | Yes (no employee carve-out) | AG only. Penalty up to $25,000 per violation [U]. HB 149 (TRAIGA, effective 2026-01-01) added an AI-training exception that does not apply "if a system is used or deployed for the purpose of uniquely identifying a specific individual" ([HB 149 enrolled](https://capitol.texas.gov/tlodocs/89R/billtext/html/HB00149F.htm)) [V]. Texas settled with Google for $1.375B, partly over Assistant voiceprints ([NatLawReview](https://natlawreview.com/article/google-agrees-1375-billion-settlement-texas-attorney-general-continues-data-privacy)) [V-secondary] | **Probably yes, least certain.** No court has read "voiceprint" in CUBI. Consent need only be informed, not written, so a fallback notice is cheap |
| **Washington**, RCW 19.375.010 | "voiceprint" as an example | **Yes**: "that is used to identify a specific individual" [V] ([RCW](https://app.leg.wa.gov/RCW/default.aspx?cite=19.375.010)) | **Yes**: excludes "audio recording or data generated therefrom" [V] | Yes | AG only | **Yes.** Also only applies to "enrol" into a database that matches to a specific person [V] |
| **Washington My Health My Data**, RCW 19.373.010 | Biometric data that "identifies a consumer" [V] | Yes | — | **No**: "Consumer" excludes "an individual acting in an employment context" [V] ([RCW](https://app.leg.wa.gov/RCW/default.aspx?cite=19.373.010)) | Private right of action | **Yes**, and workers are out of scope anyway |
| **Colorado** CPA biometric amendment, HB24-1130, effective 2025-07-01 | "Biometric identifier": data from processing of biological, physical or behavioral characteristics that *can* be used to identify; examples include voiceprints ([Venable](https://www.venable.com/insights/publications/2024/06/colorado-amends-state-privacy-law-to-include), [Littler](https://www.littler.com/publication-press/publication/implications-employers-colorados-new-biometrics-law)) [V-secondary] | Yes ("can identify") | Yes: "biometric data" excludes voice recordings and data generated from them unless used for identification [V-secondary] | **Yes**, with employer-specific rules. Applies regardless of CPA volume thresholds [V-secondary] | AG and DAs only, up to $20,000 per violation [V-secondary]. C.R.S. section number (we believe 6-1-1314) [U] | **Yes.** Thresholds cannot identify. If counsel disagrees, consent could be a condition of employment only for listed purposes (secure access, start/end of workday, workplace safety, public safety in emergencies); wake-word tuning would probably need voluntary consent [V-secondary] |
| **California CCPA/CPRA**, Civ. Code §1798.140(c), (ae) | "Biometric information" includes "voice recordings, from which an identifier template, such as … a voiceprint, can be extracted" [V] ([FindLaw](https://codes.findlaw.com/ca/civil-code/civ-sect-1798-140/)) | Yes: characteristics "used or … intended to be used … to establish individual identity" [V] | No. Voice recordings are expressly named | **Yes** (employee data in scope since 2023) | CPPA and AG; private action only for breaches | **Yes for thresholds.** But note our *ordinary* Session audio is already "voice recordings" and personal information. "Sensitive" only when processed "for the purpose of uniquely identifying a consumer" (§1798.140(ae)(2)(A)) [V]. New CPPA regulations, effective 2026-01-01, add risk assessments for some biometric and SPI processing ([CPPA](https://www.cppa.ca.gov/announcements/2025/20250923.html)) [V-secondary]; whether our processing triggers one [U] |
| **NYC** Admin. Code §22-1201 et seq. | "Biometric identifier information" includes voiceprint, used to identify ([AmLegal](https://codelibrary.amlegal.com/codes/newyorkcity/latest/NYCadmin/0-0-0-42626)) [V-secondary] | Yes | — | **No**: applies to commercial establishments and their *customers* [V-secondary] | Private right of action | **Out of scope** for a worker-only app |
| **Other state comprehensive privacy laws** (VA, CT, OR, TX TDPSA, MD, MN and others) | "Biometric data" is sensitive data needing opt-in ([Hinshaw](https://www.hinshawlaw.com/en/insights/privacy-cyber-and-ai-decoded-alert/pcad-july-2025-state-privacy-law-compliance-doj-bulk-sensitive-data-rule)) [V-secondary] | Typically yes | Typically yes, unless used to identify [U] | Typically **no** (employee/B2B exemptions) [U] | AG | **Yes** [U]. Connecticut PA 25-113 and PA 26-64 widened biometric rules [V-secondary] ([BCLP tracker](https://www.bclplaw.com/en-US/events-insights-news/us-biometric-laws-and-pending-legislation-tracker.html)); counsel should confirm the employee exemption still holds |

**New 2025–2026 laws.** We found no state that enacted a new BIPA-style voiceprint statute in 2025–2026 [V-secondary] ([BCLP tracker](https://www.bclplaw.com/en-US/events-insights-news/us-biometric-laws-and-pending-legislation-tracker.html)). The changes that matter are Colorado (in force July 2025, covers employees), Texas HB 149 (January 2026), the CPPA regulations (January 2026) and Connecticut's amendments. A New York State BIPA-style bill (S.B. 1422) is pending, not enacted [U].

### 2.2 What courts treat as a voiceprint

| Case | Product | Outcome | What made the data a voiceprint (or not) |
|---|---|---|---|
| *Delgado v. Meta*, N.D. Cal. 3:23-cv-04181, SJ denied 2026-05-19 (Illston, J.) [V] ([order](https://www.courthousenews.com/wp-content/uploads/2026/06/delgado-v-meta-unsealed-summary-judgment-order.pdf)) | Messenger voice messages, dictation, calls | Goes to trial on §15(a), (b) | Recordings linked to account IDs; account linked to name and more; Meta has in-house speaker-ID technology. "BIPA applies if it could" identify. Court refused to say where a "mere voice recording" becomes a voiceprint |
| *Zellmer v. Meta*, 104 F.4th 1117 (9th Cir. 2024) [V] (as quoted in Delgado) | Facebook face "signatures" of a non-user | Meta won | Signatures "cannot identify"; no one can reverse them to geometry. Both BIPA terms "turn on the ability to identify" |
| *G.T. v. Samsung*, 742 F. Supp. 3d 788 (N.D. Ill. 2024) [V] (quoted in Delgado); aff'd, No. 25-1120 (7th Cir. 2026-08-07) [V] ([FindLaw](https://caselaw.findlaw.com/court/us-7th-circuit/302932.html)) | On-device photo face clustering | Samsung won | District court: identifiers must be "capable of identifying". Seventh Circuit: "collect", "possess", "capture" require *control* by the company. Data that stays "parked within the confines of the user's own personal device" is outside BIPA's core concern. "Providing the tool versus using the tool" |
| *Carpenter v. McDonald's*, N.D. Ill. 1:21-cv-02906; 580 F. Supp. 3d 512 (2022) [V] (quoted in Delgado) | Drive-thru voice AI | Dismissed by stipulation, July 2023, after SJ motion ([Jones Day](https://www.jonesday.com/en/practices/experience/2023/07/mcdonalds-obtains-dismissal-after-moving-for-summary-judgment-on-bipa-claims)) [V-secondary] | Court framed the question as whether the system collects "vocal information that could be used to uniquely identify". McDonald's showed speech, not speaker, recognition |
| *Wilcosky v. Amazon*, N.D. Ill. 19-cv-5061 (2023-11-01) [V-secondary] ([Duane Morris](https://blogs.duanemorris.com/classactiondefense/2023/11/04/illinois-federal-court-allows-amazon-alexa-privacy-class-action-to-proceed/)); *Gunderson v. Amazon*, 350 F.R.D. 376 (N.D. Ill. 2025), class of ~1.2M certified [V-secondary] ([Duane Morris](https://blogs.duanemorris.com/classactiondefense/2025/11/26/the-class-action-weekly-wire-episode-128-illinois-federal-judge-certifies-class-of-1-2-million-amazon-alexa-users-in-bipa-class-action/)) | Alexa Voice ID | Claims proceed | Enrolled voice profiles. A *non-enrolled* spouse's claim survived because her voice was allegedly processed to compare against the enrolled user. Notice that Voice ID "learns your voice" was a "close call" for §15(b) |
| *In re Otter.ai Privacy Litig.*, N.D. Cal., MTD order 2026-08-13 (Lee, J.) [V-secondary] ([idtechwire](https://idtechwire.com/otter-ai-must-face-voiceprint-claims-under-illinois-biometric-law/)) | Meeting notetaker | BIPA, wiretap and CIPA claims proceed | Speakers tagged by name and allegedly recognised in later meetings |
| *McGoveran v. AWS*, 2023 WL 2683553 (N.D. Ill.) [V] (quoted in Delgado) | Call-centre voice authentication | §15(b) proceeds; §15(d) dismissed | Voiceprints extracted and used to authenticate callers. Sharing plain audio alone was not sharing a voiceprint |
| Google Assistant suits (*Morales*, Cook County 2019; *Segal*, 2024) [V-secondary] ([ClassAction.org](https://www.classaction.org/news/google-assistants-retention-of-voice-recordings-violates-il-biometric-law-class-action-says)) | Assistant, Voice Match | No merits ruling found [U] | Alleged retention of recordings and Voice Match profiles |
| Patagonia / Talkdesk (Cal. Super. Ct., filed July 2024) [V-secondary] ([The Record](https://therecord.media/patagonia-sued-privacy-invasion-california)) | Contact-centre AI | Status not found [U] | A CIPA wiretap theory, not BIPA: the AI vendor is an unconsented third party. Related: *Ambriz v. Google* (N.D. Cal., MTD denied 2025-02-10) applied a "capability" test to AI vendors under CIPA §631 ([Goodwin](https://www.goodwinlaw.com/en/insights/publications/2025/02/alerts-practices-dpc-ftec-ai-voice-products-subject-to-california-invasion-of-privacy-claims)) [V-secondary] |

**Pattern.** Courts look for three things: (1) features that describe the *speaker* rather than the *words*, (2) storage or control by the company, and (3) a link to identity (account, name, enrolment) plus the means to match. Remove any one and the defendant usually wins. Remove all three and there is little to argue about.

### 2.3 Design facts that keep idea 12 outside

| # | Design fact | Which test it answers |
|---|---|---|
| D1 | Output is only per-keyword trigger thresholds and boosting scores, quantised to a coarse grid (say 0.05 steps) | Cannot identify: thousands of people share any one value (Zellmer) |
| D2 | Enrolment audio lives in RAM only and is zeroed after the scalars are computed. Same rule as the pre-roll ring ([10-android-security.md](../android-research/10-android-security.md) A1) | Nothing to "collect" or "possess" beyond the scalars |
| D3 | No speaker embedding, i-vector, x-vector, or intermediate encoder output is stored. The KWS model's weights are never adapted | No "template"; no CCPA "identifier template … can be extracted" |
| D4 | Scalars stay on the phone. They are not uploaded, not backed up, not in telemetry. A factory reset or reinstall loses them | Samsung "control" test (7th Cir. 2026); no server-side link |
| D5 | Scalars are keyed to the *device*, not the worker account. A shared crew phone keeps one profile | No link to identity (Delgado) |
| D6 | Scalars are never used to decide *who* is speaking. They only move the wake threshold | No identification purpose (CCPA, Colorado, Washington, Texas HB 149 wording) |
| D7 | Notice text says plainly: "Tuning adjusts how sensitive the wake word is. It does not create a voiceprint and keeps no recording." | Answers the Wilcosky "close call" on notice, and Texas "informs" if counsel wants belt and braces |
| D8 | Optional lower-risk variant: tune from the noise floor and the false-wake count only, with no voice enrolment | Removes the question entirely; costs some accuracy |

One honest caveat. A threshold tuned to one voice does carry a tiny amount of information about that voice. We think it is far below "capable of identifying", but no court has ruled on scalar parameters. That is question C1.

---

## 3. Idea 14: does it reduce all-party-consent exposure, and is it biometric?

### 3.1 All-party consent states (in-person conversations)

The commonly quoted list is 13 states: CA, CT, DE, FL, IL, MD, MA, MT, NV, NH, OR, PA, WA ([Kilpatrick Townsend, July 2024](https://ktslaw.com/blog/globalprivacy-and-cybersecuritylaw/2024/7/wiretap-laws-in-the-united-states)) [V-secondary]. For an in-person field app the real list is shorter, because several of those are all-party only for phone calls.

| State | Statute | In-person rule | Only "private"/"confidential" talk? | Notice that helps | Status for us |
|---|---|---|---|---|---|
| California | Penal Code §632 | All parties, for a "confidential communication" [V] ([FindLaw](https://codes.findlaw.com/ca/penal-code/pen-sect-632/)) | Yes. Excludes public gatherings and "any other circumstance in which the parties … may reasonably expect that the communication may be overheard or recorded" [V]. A conversation is confidential if a party reasonably expects it is not being overheard or recorded (*Flanagan v. Flanagan*, 27 Cal.4th 766 (2002)) [V-secondary] ([Stanford SCOCAL](https://scocal.stanford.edu/opinion/flanagan-v-flanagan-32179)) | Audible cue plus visible device makes recording "reasonably expected" | **All-party.** $5,000 per violation, no actual damages needed (§637.2) [V] ([FindLaw](https://codes.findlaw.com/ca/penal-code/pen-sect-637-2/)) |
| Florida | Fla. Stat. §934.03 | All parties [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/florida)) | Yes, "oral communication" needs a reasonable expectation of privacy (§934.02) | Same | **All-party** |
| Illinois | 720 ILCS 5/14-2 | All parties, for a "private conversation" [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/illinois)) | Yes, at least one party reasonably expects privacy (§14-1(d)) | Same | **All-party.** Felony |
| Maryland | Cts. & Jud. Proc. §10-402 | All parties [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/maryland)) | Yes, private conversations only (*Agnew v. State*, 2018) | Same | **All-party.** Felony |
| Massachusetts | G.L. c. 272 §99 | All parties; but only **secret** recording is barred [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/massachusetts)) | **No** expectation-of-privacy limit, but recording known to all is outside the law (*Curtatone v. Barstool Sports*, 2021) | Making recording obvious is the defence | **All-party, strictest.** Notice is the main control |
| Montana | Mont. Code §45-8-213 | Knowledge of all parties, for "hidden" devices [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/montana)) | Effectively yes | "Persons given warning" exception | **All-party (knowledge).** A warning suffices |
| New Hampshire | RSA 570-A:2 | All parties [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/new-hampshire)) | Yes, no consent needed where no reasonable expectation | Same | **All-party.** Felony |
| Pennsylvania | 18 Pa.C.S. §§5703, 5704(4) | All parties [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/pennsylvania)) | Yes (§5702) | Consent found where parties "knew or reasonably should have known" (*Commonwealth v. Byrd*, 2020) | **All-party.** Felony, civil $100/day or $1,000 |
| Washington | RCW 9.73.030 | All parties, for a "private conversation" [V] ([RCW](https://app.leg.wa.gov/RCW/default.aspx?cite=9.73.030)) | Yes; third party present usually means not private [V-secondary] | **Consent "considered obtained"** when announced to all parties and the announcement is recorded (§9.73.030(3)) [V] | **All-party, but an announcement cures it** |
| Oregon | ORS 165.540(1)(c) | All participants must be "specifically informed" [V] ([text](https://oregon.public.law/statutes/ors_165.540)) | Exceptions for **unconcealed** devices at public meetings and private meetings where all "knew or reasonably should have known" [V] | Unconcealed device plus cue | **All-party (informed).** The 2023 panel ruling striking it was reversed en banc, 125 F.4th 929 (9th Cir. 2025) ([ABA Journal](https://www.abajournal.com/news/article/oregon-law-barring-secret-audio-recordings-does-not-violate-first-amendment-en-banc-appeals-court-says)) [V-secondary]; cert denied 2025-10-06, No. 24-1061 [V] ([docket](https://www.supremecourt.gov/docket/docketfiles/html/public/24-1061.html)). The RCFP Oregon page is out of date on this |
| Delaware | 11 Del. C. §1335(a)(4) vs §2402(c)(4) | Statutes conflict; treat as all-party [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/delaware)) | Yes | Same | **Treat as all-party** |
| Michigan | MCL §750.539c | Third parties need all; participant recording unsettled (*Sullivan v. Gray*) [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/michigan)) | Yes (*People v. Stone*) | Same | **Treat as all-party for bystanders.** Not on the Kilpatrick list |
| Connecticut | Gen. Stat. §52-570d; §53a-187 | In person: one party. Phone: all parties (civil) [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/connecticut)) | — | — | **One-party for our use** |
| Nevada | NRS §200.650 (in person), §200.620 (phone) | In person: one party. Phone: all parties [V-secondary] ([RCFP](https://reporterscommittee.org/reporters-recording-guide/nevada)) | — | — | **One-party for our use** |

**For an in-person app, our working list is 12:** CA, DE, FL, IL, MD, MA, MI (for non-parties), MT, NH, OR, PA, WA. CT and NV drop out (phone-only), MI and OR come in. This replaces the "about a dozen" in [01-red-team.md §5.1](../android-research/01-red-team.md). Hawaii is sometimes listed for in-person recording in private places [U].

### 3.2 Does "workplace" or "public place" change the analysis?

Yes, in most of these states. The trigger is a conversation that someone reasonably expects is *not being recorded*.

- **Roadside, substation yard, bucket truck in public view.** Usually no reasonable expectation; CA §632(c) excludes it, and FL, IL, MD, NH, PA, WA, MI work the same way [V]/[V-secondary].
- **Inside a customer's home, or a private chat between two homeowners in their yard.** Likely confidential. This is the high-risk case.
- **Crew-mates talking in the cab.** Workplace does not automatically remove privacy. In *Sanders v. ABC*, 20 Cal.4th 907 (1999), the California Supreme Court held that being overheard by co-workers does not by itself defeat an expectation of privacy against covert recording ([Stanford SCOCAL](https://scocal.stanford.edu/opinion/sanders-v-american-broadcasting-companies-31927)) [V-secondary]. The employer's notice and the worker's own consent cover the worker, not the crew-mate. Crew-mates should get the same notice (question C9).
- **Massachusetts** is different. There is no expectation-of-privacy limit, only a ban on *secret* recording. Open, announced recording is outside it [V-secondary].
- **Washington** lets an announcement stand in for consent if the announcement is itself recorded [V].

**Our proposed reading:** the risk is not "recording in all-party states" in general. It is (a) speech of people who don't know the phone is recording, (b) in places where they expect privacy, (c) in conversations the worker is not part of. The existing controls (visible start, earcons, the OS mic indicator, optional LED in all-party states, [10-android-security.md §5.2](../android-research/10-android-security.md)) address (a). Idea 14 is a partial control for (c).

### 3.3 Does idea 14 reduce exposure?

| Mechanism | Effect on exposure | Strength |
|---|---|---|
| Trim far-field speech **after** the Session is written | The recording already happened (CA §632 bars "record"). It does cut later disclosure, retention and use, and makes damages arguments easier | Weak |
| Drop far-field frames **before** they reach the encrypted file (RAM only, like the pre-roll) | Far-field speech is never stored. Arguably not "recorded". Still "eavesdrop … by an amplifying or recording device" in CA [U] | Moderate |
| Flag for review, keep audio | Helps a human redact before export. No legal reduction by itself | Weak |
| Federal Wiretap Act, worker not a party | One-party consent needs a *party* ([§2511(2)(d)](https://www.govinfo.gov/content/pkg/USCODE-2021-title18/html/USCODE-2021-title18-partI-chap119-sec2511.htm)); "oral communication" needs a justified expectation of non-interception ([§2510(2)](https://www.govinfo.gov/content/pkg/USCODE-2021-title18/html/USCODE-2021-title18-partI-chap119-sec2510.htm)) [V-secondary]. Dropping far-field, non-party talk is exactly the right control, in **every** state | Moderate to strong for this case |
| Third-party-vendor wiretap theory (CIPA §631: Otter, Patagonia, *Ambriz*) | If we process audio on our server, plaintiffs may call us an unconsented third party. Less bystander audio reaching the server means fewer such plaintiffs. Our role as a processor with no own-use rights should be in the customer contract (question C11) | Moderate |

Errors matter. A far-field detector will miss some bystanders (people standing close) and will cut some of the worker's own speech (worker turned away). It cannot be the *only* control, and the feature must never be described to customers as making bystander recording lawful. Accuracy on the field fixture suite should be measured before any claim.

### 3.4 Is idea 14 itself biometric processing?

**Our proposed answer: no, if it uses only level and direction.**

- Level, direct-to-reverberant ratio and inter-mic time or level difference describe the *sound field*, not the person. They change when the same person steps back. They are not "biological characteristics" (WA, CCPA, Colorado) or a "voiceprint" (BIPA, CUBI), and cannot identify anyone.
- It becomes biometric the moment it asks "does this voice match the worker's?" Comparing a bystander's voice to an enrolled voice is the theory that kept the non-enrolled spouse in *Wilcosky* [V-secondary].
- Anonymous per-clip diarization ("Speaker A / B" within one clip, using embeddings) is a middle case. [01-red-team.md](../android-research/01-red-team.md) already called it unsettled. We propose not using it for idea 14.

Design facts that keep it outside:

| # | Design fact |
|---|---|
| B1 | Features are signal level, inter-mic level and phase difference, and reverberation only. No spectral speaker features (MFCC statistics, pitch profiles, embeddings) |
| B2 | No reference voice. Nothing about the worker's voice is stored or compared |
| B3 | Labels are per segment (near / far / unsure) and never linked across Sessions or to a person |
| B4 | Runs on the phone. Only the label and the trimmed audio follow the normal Session path |
| B5 | Documented as "proximity detection", never as "voice recognition" or "wearer verification" (naming affected the Alexa notice ruling) |

---

## 4. What changed versus earlier research

| Earlier statement | Update |
|---|---|
| "About a dozen states … FL, IL, MD, MA, MT, NH, PA, WA" (01 §5.1) | 12 states for in-person use; CT and NV are phone-only; OR and MI added; Oregon's law upheld en banc in 2025 |
| "Whether anonymous per-clip diarization falls under BIPA" unverified (01) | Still unsettled. Delgado (2026) refused to draw the recording/voiceprint line. Avoid it |
| BIPA 2024 amendment [V-secondary] (11 §7.9) | Unchanged; no 2025–26 amendment enacted |
| CUBI: Meta $1.4B (01 §5.2) | Add Google $1.375B (2025), incl. Assistant voiceprints; HB 149 amendments in force 2026-01-01 |
| — | New: Colorado biometric rules cover employees since 2025-07-01; G.T. v. Samsung (7th Cir. 2026) on-device "control" test; Delgado (2026) "capability plus linkage" test |

---

## 5. Do ideas 12 or 14 conflict with ADR-0001?

ADR-0001 says: "the app does **no speaker identification of any kind**, including wearer verification, until legal review says otherwise" ([ADR-0001](../adr/0001-us-only-english-pilot.md)).

| Idea | Conflict? | Why |
|---|---|---|
| 12 | **No, if D1–D6 hold.** Yes if it stores an embedding or adapts the model to one voice | Thresholds never answer "who is speaking". The ADR's reason (BIPA, CUBI voiceprints) is not triggered |
| 14 | **No, if B1–B5 hold.** Yes if it compares against the worker's voice | Proximity answers "how far away", not "who". But it is close to *wearer verification* in purpose: keeping the wearer's speech. The difference is method, and the ADR should say so |

**Proposed clarification for ADR-0001** (for the team to decide; we have not edited the ADR):

> "Speaker identification" means any processing that extracts features describing a person's voice and compares them with a stored reference, or links voices across Sessions or to a person. Calibrating keyword thresholds without storing voice features (idea 12) and detecting near-field versus far-field speech from level and direction alone (idea 14) are not speaker identification.

---

## 6. Questions for counsel (gate G5.0)

Ready to send. Each has our proposed answer. Please mark agree / disagree / needs more facts.

**Biometric (idea 12)**

- **C1.** A 30-second on-phone enrolment computes per-keyword thresholds (a few floats, coarsely quantised). The audio is held in RAM and erased. No embedding or model change is stored. The floats stay on the device, tied to the device, not the worker. Is this a "biometric identifier", "biometric information" or "voiceprint" under BIPA (740 ILCS 14/10)? *Proposed: no. It is not capable of identifying (Zellmer; G.T. v. Samsung), and we never possess or control it off the device (G.T. v. Samsung, 7th Cir. 2026).*
- **C2.** Same facts under Texas CUBI §503.001, where "voiceprint" has no "used to identify" qualifier. *Proposed: no. As a fallback, a one-line written notice and in-app consent before enrolment, since CUBI needs informed consent, not a written release.*
- **C3.** Same facts under Colorado's biometric amendment (HB24-1130) for Colorado-resident employees. *Proposed: no biometric identifier. If counsel disagrees, should consent be voluntary (not a condition of employment), and does "workplace safety" cover a hands-free hazard-reporting tool?*
- **C4.** Same facts under CCPA §1798.140(c). *Proposed: not biometric information, because no identifier template can be extracted from thresholds and nothing is used to establish identity.*
- **C5.** Do any other state laws that cover employees reach these facts (Connecticut PA 25-113 or 26-64, any 2026 enactment we missed)? *Proposed: no.*
- **C6.** Should we ship the lower-risk variant (tuning from noise floor and false-wake counts only, no voice enrolment) instead? *Proposed: start with it, and add voice enrolment only if accuracy needs it.*

**All-party consent (idea 14 and generally)**

- **C7.** Please confirm the in-person all-party list for a field app: CA, DE, FL, IL, MD, MA, MI (for non-parties), MT, NH, OR, PA, WA; CT and NV one-party in person. Anything for Hawaii? *Proposed: as listed.*
- **C8.** Which notice controls satisfy each state? Specifically: (a) does an audible start earcon plus a visible phone and the Android mic indicator make recording "reasonably expected" under CA §632(c)? (b) Is it "not secret" under MA c. 272 §99? (c) Is it a "warning" under MT §45-8-213? (d) Does it count as "specifically informed" or an "unconcealed" device under ORS 165.540? (e) Would a short spoken announcement recorded at Session start satisfy RCW 9.73.030(3)? *Proposed: (a)–(d) likely yes for people within earshot; (e) yes, and we can add it as an org setting for WA.*
- **C9.** Do crew-mates need their own notice and acknowledgment, beyond the worker who starts the shift? *Proposed: yes, the same onboarding notice for every crew member on the customer's side.*
- **C10.** Does dropping far-field speech **before** it is written to storage reduce liability under CA §632 (which bars "eavesdrop upon or record") and the federal Wiretap Act for conversations the worker is not part of? Does trimming **after** storage help at all? *Proposed: pre-storage dropping helps materially for non-party conversations; post-storage trimming only reduces downstream harm.*
- **C11.** Are we exposed to the CIPA §631 third-party theory (Otter, Patagonia/Talkdesk, *Ambriz v. Google*) as the server-side processor? What contract terms should the customer agreement carry (processor only, no own use, no training on customer audio)? *Proposed: yes some exposure; mitigate by contract and by never using customer audio for our own purposes.*
- **C12.** In homes and other private property, should recording be paused, or should the worker give a spoken notice? *Proposed: an org setting "announce on private property", on by default in all-party states.*

**Biometric (idea 14)**

- **C13.** Is near/far detection from signal level, inter-mic level and phase, and reverberation, with no reference voice and no cross-Session linking, "biometric" under any of the laws above? *Proposed: no.*
- **C14.** Is anonymous per-clip diarization with speaker embeddings, never stored, safe to use for idea 14? *Proposed: do not use it; the law is unsettled.*

**Outside the two ideas, raised by this research**

- **C15.** Our ordinary Session audio is linked to a worker account. Under *Delgado v. Meta* (N.D. Cal. 2026), voice recordings plus account linkage plus in-house speaker-ID capability can create a triable voiceprint claim. Is it enough that the pilot server has no speaker-embedding model and that our policy forbids one? *Proposed: yes, with a written policy, a BIPA §15(a)-style public retention schedule as a precaution, and a check that the legacy WeSpeaker model in `vrec` is not deployed.*
- **C16.** Should ADR-0001 adopt the definition of "speaker identification" in §5? *Proposed: yes.*

---

## Sources not reached

These pages refused automated access; facts from them are marked [V-secondary] or [U] above: the Illinois General Assembly BIPA page, the Texas statutes site, Justia statute pages, the ABA voiceprint article, the Colorado signed bill (image-only PDF), and the California leginfo site.
