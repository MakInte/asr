# Birdseye server: deployment, tenancy and compliance for US electric utilities

Research date: 2026-12-17. About 18 search/fetch calls. Sources from 2023–2026 unless dated otherwise. Claims marked **[unverified]** come from background knowledge and were not confirmed by a source in this session.

## 1. How co-ops and municipal utilities buy and run software; do they accept multi-tenant SaaS?

### Takeaway
Co-ops already run their core systems (CIS/billing, OMS, mapping) on vendor-hosted cloud from their own software cooperative, NISC, which now builds SaaS on AWS. Their GIS increasingly runs on Esri's multi-tenant ArcGIS Online. So multi-tenant SaaS is normal for this buyer. Their worries are losing control of data and cyber risk, not hosting in itself. I found no survey with hard numbers on co-op cloud adoption or IT staffing.

### Cited Findings
- NISC (National Information Solutions Cooperative, the member-owned software vendor for many co-ops) chose AWS as its preferred cloud provider to build SaaS and cloud-native products, including meter data management. — [AWS for Industries blog](https://aws.amazon.com/blogs/industries/national-information-solutions-cooperative-selects-aws-as-its-preferred-cloud-provider)
- NISC runs a "Cooperative Cloud" that hosts its MDMS, SmartHub, AppSuite, iVUE Connect and Mosaic. iVUE Connect is the cloud front end to the iVUE enterprise system, and its updates roll out centrally. — [NISC catalog (2020, older)](https://www.nisc.coop/pdf/2020_NISC_Solutions_and_Services_Catalog.pdf); [NISC/APPA iVUE Connect case study (2017, older)](https://www.nisc.coop/pdf/2017%20NISC%20APPA%20-%20iVUE%20Connect%20-%20Case%20Study.pdf)
- NISC's OMS is built into iVUE. NISC had implemented 250 OMS systems by 2015. — [NISC OMS milestone (2015, older)](https://www.nisc.coop/?p=8756)
- NRECA's own article on co-op cloud use says many utility managers find the cloud hard to understand and fear losing control of sensitive data. It also says the cloud can be cost-effective and can strengthen cybersecurity. The article is undated. — [NRECA TechSurveillance](https://www.cooperative.com/programs-services/bts/Pages/TechSurveillance/Does-the-Cloud-Have-a-Silver-Lining-for-Electric-Cooperatives.aspx)
- NRECA surveyed technology trends at PowerXchange/TechAdvantage 2024 (advisory dated July 2024). The public page has no cloud or staffing figures. A January 2026 NRECA advisory cites the same survey: 54% of respondents were interested in AI. — [NRECA Tech Trends 2024](https://www.cooperative.com/programs-services/bts/Pages/Technology-Trends-Survey-Results-2024.aspx); [NRECA AI advisory Jan 2026](https://www.cooperative.com/programs-services/bts/Documents/Advisories/Advisory-Using-AI-to-Benefit-Co-op-Operations-Jan-2026.pdf)
- NRECA's DOE-funded RC3 program built cyber self-assessment tools "to meet the unique needs of small- to mid-sized cooperatives" and ran SANS training vouchers for co-op staff with limited capability. Its successor is the DOE Rural and Municipal Utility Cybersecurity (RMUC) program (House testimony, January 2026). — [NRECA RC3 overview](https://www.electric.coop/rural-cooperative-cybersecurity-capabilities-program-rc3); [RC3 SANS voucher insights](https://www.cooperative.com/programs-services/bts/rc3/Pages/RC3-SANS-Voucher-Program-Insights.aspx); [Melby testimony 2026-01-13](https://democrats-energycommerce.house.gov/sites/evo-subsites/democrats-energycommerce.house.gov/files/evo-media-document/witness_testimony_melby_01.13.26_0.pdf)
- Municipal example: Denton Municipal Electric is an Esri case study for electric GIS and field work. — [Esri case study](https://www.esri.com/en-us/industries/electric-gas-utilities/segments/electric/denton-municipal-electric-case-study)
- In a utility study across all ownership types, Oracle/Zpryme found respondents weighing both SaaS and private cloud/hosting. The study date is unclear (circa 2019). — [Digitalisation World summary](https://c.digitalisationworld.com/news/58031/utilities-accelerate-move-to-the-cloud)

### Inferences
- The co-op buying channel runs through trusted cooperative institutions: NISC, NRECA, statewide associations and G&Ts. A vendor that integrates with NISC iVUE/OMS and Esri ArcGIS Online, and can be offered through those channels, fits how these buyers already buy.
- Multi-tenant SaaS is acceptable to most small co-ops and municipal utilities, because their GIS (ArcGIS Online) and CIS/OMS (NISC Cooperative Cloud) are already vendor-hosted. The sales objection to expect is data ownership and control. Answer it with an export guarantee, per-tenant encryption keys, US-only hosting and a security questionnaire pack, not with an on-prem install.
- Small co-ops with few IT staff cannot operate a self-hosted server well. Making on-prem the default would push upgrade and patching work onto people who do not have time for it.

### Gaps
- No co-op or municipal-utility-specific statistics found on cloud/SaaS adoption or IT headcount. The full NRECA 2024 survey advisory PDF and the paywalled Gartner 2024 Power & Utilities Cloud Survey were not accessible.
- No APPA or public-power-specific cloud survey found.
- Milsoft hosting options (DisSPatch OMS, WindMil) were not verified. **[unverified]** Milsoft has historically sold on-premises software, with hosted options added later.
- NRTC programs and statewide-association purchasing programs were not researched in this session.

## 2. What NERC CIP requires of a vendor storing field observations, and who is subject to CIP

### Takeaway
CIP binds only NERC-registered entities with BES Cyber Systems, never the vendor directly. Distribution-only co-ops and municipal utilities that are not registered, or that own only low-impact assets, carry few or no obligations around BCSI (BES Cyber System Information). Since CIP-004-7/CIP-011-3 took effect on 2024-01-01, storing BCSI in the cloud is allowed. Entities with medium- or high-impact systems will expect a vendor to support their BCSI access controls and their encryption/key-management choices, and to provide documentation for audits. A dedicated cloud standard (Project 2023-09, draft "CIP-016") is still in development.

### Cited Findings
- CIP-004-7 and CIP-011-3 took effect on 2024-01-01. They separate identifying BCSI (CIP-011-3 R1.1) from protecting it (R1.2), and they add a "provisioned access" concept in CIP-004-7 R6. The changes removed wording that had effectively barred cloud storage of BCSI. — [NERC ERO-endorsed implementation guidance: CIP-004-7 R6 / CIP-011-3 R1 Cloud Solutions for BCSI](https://www.nerc.com/pa/comp/guidance/EROEndorsedImplementationGuidance/CIP-004-7%20R6%20and%20CIP-011-3%20R1%20-%20Cloud%20Solutions%20for%20BCSI%20(RSTC).pdf)
- NERC's BCSI cloud encryption guideline describes two key-management models. In the first, the registered entity holds the keys, which keeps the cloud provider's access to BCSI under the entity's control. In the second, the entity and provider share key management. The guideline also covers HSMs. — [NERC Security Guideline: BCSI Cloud Encryption](https://www.nerc.com/comm/RSTC_Reliability_Guidelines/Security_Guideline_BCSI_Cloud_Encryption.pdf); [NERC primer on cloud BCSI protection](https://www.nerc.com/comm/RSTCReviewItems/1_14_SG_Primer_Cloud_BCSI_Protection%20-%20CLEAN.pdf)
- Entities need documentation from the service provider to show compliance with CIP-004-7 R6 and CIP-011-3 R1.2. AWS and Microsoft publish BCSI compliance guides. Microsoft's pre-filled RSAW narratives still cite the superseded CIP-004-6/CIP-011-2. — [AWS BCSI compliance guide](https://aws.amazon.com/blogs/industries/new-compliance-guide-nerc-cip-standards-for-bes-cyber-system-information-on-aws); [AWS Config NERC BCSI best practices](https://docs.aws.amazon.com/config/latest/developerguide/operational-best-practices-for-nerc.html); [Microsoft NERC offering](https://learn.microsoft.com/de-de/compliance/regulatory/offering-nerc-cip)
- Virtualization: FERC Order No. 919 (Docket RM24-8-000, issued 2026-03-19) approved 11 modified CIP standards. It added four new glossary terms (Cyber System, Management Interface, Shared Cyber Infrastructure, Virtual Cyber Asset) and revised 18 definitions. The order is effective 2026-05-26, and the revised standards apply about 24 months later (reported as 2028-04-01; confirm in the order). The standards permit virtualization but do not require it. — [FERC Order 919](https://www.ferc.gov/sites/default/files/2026-03/RM24-8-000.pdf); [Federal Register 2026-05716](https://www.federalregister.gov/documents/2026/03/24/2026-05716/order-no-919-virtualization-reliability-standards); [JD Supra summary](https://www.jdsupra.com/legalnews/ferc-approves-virtualization-cip-3735997/)
- Cloud standard: NERC Project 2023-09 (Risk Management for Third-Party Cloud Services) would allow, but not require, cloud services for CIP systems, putting them on par with other third parties. In 2025 the drafting team was writing a draft CIP-016 and trying to reuse CIP-013 supply-chain language. NERC's January 2026 CIP Roadmap raised its priority to "High". The initial ballot was targeted for September 2026. I could not confirm whether that ballot happened. — [WECC update, March 2026](https://www.wecc.org/sites/default/files/documents/meeting/2026/C4%20Project%202023-09%20Risk%20Management%20for%20Third-party%20Cloud%20Services.pdf); [NERC project page](https://nerc.com/pa/Stand/Pages/Project-2023-09-Risk-Management-for-Third-Party-Cloud-Services.aspx)
- Applicability: CIP-002-8 covers Distribution Providers only for specific BES-protection equipment, such as UFLS/UVLS systems in a load-shedding program required by a NERC or Regional standard (300 MW threshold), plus certain related systems. — [CIP-002-8](https://www.nerc.com/pa/Stand/Reliability%20Standards/CIP-002-8.pdf)
- About 1,673 US entities were subject to mandatory Reliability Standards as of June 2025. The figure came from a partly garbled snippet; verify it. Most BES Cyber Systems are low impact. FERC staff contrast roughly 140 requirements for medium impact with about 15, mostly plan-based, for low impact. — [Federal Register 2026-05711](https://www.govinfo.gov/content/pkg/FR-2026-03-24/html/2026-05711.htm); [FERC CIP audit lessons learned FY2026](https://www.ferc.gov/sites/default/files/2026-10/26_Lessons%20Learned_1014_1000.pdf)
- FERC's FY2026 CIP audit lessons (October 2026): a registered entity "may delegate performance of a task, but not responsibility". Staff recommended contracts that provide records and audit support. They also recommended limiting AI tools' access to BCSI under CIP-011, treating AI tools as service accounts under CIP-007, managing access through CIP-004-7 R4–R6, and assessing vendor AI risk in CIP-013 plans using the NIST AI RMF. The report is nonbinding. — [Morgan Lewis, 2026-10-21](https://www.morganlewis.com/zh-tw/blogs/powerandpipes/2026/10/lessons-learned-from-fy2026-cip-audits-prioritizes-registration-third-parties-and-ai-usage)

### Inferences
- For the first buyers (distribution co-ops and municipal utilities), CIP is mostly not a direct obligation. Most are either not NERC-registered for CIP purposes or own only low-impact assets, and CIP-011 BCSI requirements apply only to medium- and high-impact systems **[unverified detail: low-impact entities have no CIP-011 obligation; check CIP-011-3 applicability table]**. Field notes on distribution poles and lines are generally not BCSI. Notes on substations or transmission assets of a registered entity might be. The customer classifies BCSI; the vendor does not.
- Building now makes it easier to sell to IOUs and G&Ts later: tag each observation by asset class so BCSI-candidate records can be segregated; use per-tenant encryption keys with a customer-managed KMS option (the NERC "entity holds keys" model); log provisioned access with quarterly access-review exports (CIP-004-7 R6); and fill in a CIP-013 supply-chain questionnaire. FERC's 2026 AI findings bear directly on Birdseye's LLM extraction pipeline: a customer with BCSI must be able to see and control which AI services touch that data.
- Hosting on AWS or Azure (including GovCloud/Azure Government) lets Birdseye inherit those providers' published BCSI guides.

### Gaps
- Exact current status of Project 2023-09 after the September 2026 ballot target was not found.
- I did not confirm how many co-ops or municipal utilities are NERC-registered, or how many own medium-impact assets.
- CIP-013-2 vendor obligations were not fetched. **[unverified]** CIP-013 requires entities with high- or medium-impact systems to keep supply-chain risk management plans covering vendor incident notification, vendor remote access and software integrity, which shows up as vendor questionnaires and contract clauses.

## 3. What comparable products offer: SaaS or on-prem, and certifications

### Takeaway
The GIS/field incumbent, Esri, offers both multi-tenant SaaS (ArcGIS Online, FedRAMP Moderate) and self-managed ArcGIS Enterprise. Utility mobile-workforce vendors such as Clevest offer both on-prem and cloud. Offering both is the market norm. A SaaS-first entrant still needs a credible assurance story: FedRAMP, SOC 2 or a questionnaire pack.

### Cited Findings
- ArcGIS Online: FedRAMP Tailored Low in 2018, FedRAMP Moderate agency authorization in May 2023, listed as Moderate on the FedRAMP Marketplace in July 2024. — [Esri trust: FedRAMP](https://trust.arcgis.com/en/compliance/fedramp.htm); [ArcGIS blog](https://www.esri.com/arcgis-blog/products/arcgis-online/administration/arcgis-online-fedramp-moderate-authorized/)
- Esri's corporate SOC 2 covers internal systems only, not its products or customer data. Its 2024 HECVAT Lite says there is no SOC 2 for ArcGIS Online, relying on FedRAMP Moderate instead. — [ArcGIS Trust Center compliance](https://trust.arcgis.com/en/compliance/compliance.htm); [HECVAT Lite AGOL 2024](https://trust.arcgis.com/en/documents/HECVAT_LITE_AGOL_2024.pdf)
- Clevest (mobile workforce management) can be deployed on-premise or in the cloud and has been chosen by more than 270 utilities. IFS acquired it in 2020; one profile says it now belongs to Itron **[unverified]**. — [FortisBC/IFS case study](https://www.ifs.com/-/media10/project/ifs/ifs/assets/fortisbc-customer-case-study-(1).pdf); [T&D World on IFS acquisition](https://www.tdworld.com/electric-utility-operations/article/21146984/ifs-acquires-mobile-workforce-management-provider)
- Oracle Utilities OMS markets a browser-based client so storm managers can log in from anywhere, and a mobile app so crews can post updates directly, easing control-room load during storms and wildfires (vendor marketing). — [Oracle OMS](https://www.oracle.com/utilities/products/outage-management-system/)
- A large US public utility is moving off legacy systems to a cloud platform on Microsoft Azure. — [Deloitte case study 2024](https://www.deloitte.com/content/dam/assets-shared/docs/services/consulting/2024/large-us-public-utility-provider-unifies-digital-infrastructure.pdf)

### Inferences
- Esri is the main comparable: multi-tenant SaaS with FedRAMP for government and regulated buyers, plus a self-managed edition for those who insist. Birdseye should integrate with ArcGIS Online/Enterprise rather than compete with it. Survey123 and Field Maps inherit ArcGIS Online's FedRAMP status **[unverified that it covers them explicitly]**.

### Gaps
- Not verified: Tempest 365, TerraGo Edge, Milsoft DisSPatch and NISC certification status (SOC 2 or otherwise). Searches returned nothing usable.
- I found no public evidence of whether Clevest holds SOC 2.

## 4. SOC 2 Type II, FedRAMP, GovRAMP and DOE: when needed, cost and timeline

### Takeaway
For a two-person startup, SOC 2 Type II is the realistic first certification. Expect roughly $20–60K in year one (audit plus compliance-automation platform) and 6–15 months, with at least a 3-month observation window. Plan it for when IOU or large-utility deals require it. FedRAMP is out of reach and not needed for utilities. GovRAMP (formerly StateRAMP) Core or Progressing Snapshot is a cheap credential if municipal or state buyers ask for it. Co-ops and municipal utilities usually accept a security questionnaire at first **[inference]**.

### Cited Findings
- SOC 2 Type II timeline: readiness 1–3 months, then 3–12 months of observation (minimum 3, 6 commonly recommended), then 4–8 weeks of fieldwork. The full process is often 6–15 months. — [soc2auditors.org, startup Type 2 cost](https://soc2auditors.org/insights/soc-2-type-2-audit-cost/); [Drata SOC 2 cost](https://drata.com/learn/soc-2/cost)
- Auditor fees for a startup run about $10–45K depending on source and firm. Boutique startup-focused firms cost less. Compliance platforms (Vanta, Drata and others) run about $5–25K a year; one founder reported $5–8K. Readiness assessments cost $5–15K. Engineering time is a major hidden cost. These figures come mostly from vendor marketing. — [Vanta SOC 2 audit cost](https://www.vanta.com/collection/soc-2/soc-2-audit-cost); [Scrut 2026 breakdown](https://www.scrut.io/soc-2/cost-of-soc-2-audit); [DEV Community founder account](https://dev.to/robertatkinson3570/soc-2-cost-us-47k-here-59bf)
- StateRAMP renamed itself GovRAMP on 2025-02-14, keeping existing statuses. GovRAMP Core status launched on 2025-05-05: validated by the GovRAMP PMO without an independent 3PAO assessment. Arizona and Utah plan to accept Core in contracts. The Progressing Security Snapshot is the entry route for small providers, with quarterly snapshots and monthly PMO calls. Small-business discounts apply. Annual fees were listed as about $9,500 for Progressing Snapshot and $14,500 for Core; the tier labels were unclear, so verify. — [GovRAMP Core](https://govramp.org/news/blog/govramp-introduces-core-status); [GovRAMP rebrand](https://govramp.org/blog/stateramp-announces-rebrand-to-govramp-reflecting-mission-to-unite-public-and-private-sectors-in-advancing-cybersecurity/); [GovRAMP pricing](https://govramp.org/pricing-overview); [GovRAMP small business](https://govramp.org/providers/small-business/)
- New state cloud rules (2026) are changing which vendors can sell to government. — [Route Fifty, Sept 2026](https://www.route-fifty.com/digital-government/2026/09/new-state-cloud-rules-are-rewriting-who-can-sell-government/415864/)

### Inferences
- Suggested order: (1) now, publish a security overview, fill in standard questionnaires (HECVAT-style or SIG Lite), and adopt the NIST CSF / DOE C2M2 vocabulary that co-ops learned through RC3; (2) start a compliance-automation platform early, since evidence collection is the costly part; (3) get SOC 2 Type I, then Type II, timed to the first IOU or G&T opportunity; (4) pursue GovRAMP Core only if a municipal or state procurement requires it.
- A DOE CESER Topic 8 SBIR award is a research grant, not a FedRAMP-triggering federal system. FedRAMP applies when a federal agency uses the cloud service, which is not the plan.

### Gaps
- I did not verify whether DOE SBIR Phase I/II awards impose security requirements (for example NIST SP 800-171 or CUI handling).
- No data on how many co-ops or municipal utilities actually require SOC 2 in RFPs.
- I did not check whether municipal utilities in GovRAMP-participating states fall under state cloud-authorization rules.

## 5. Customer-hosted delivery options for a two-person team

### Takeaway
Vendors that ship both SaaS and self-hosted do it from one codebase, but they treat self-hosted as a separate product with its own release, support and docs costs. Sentry's self-hosted edition, for example, is Docker Compose with community-only support. GitLab Dedicated (single-tenant, vendor-run, in the customer's chosen AWS region) is the model closest to what regulated buyers want without making them operate it. For two developers, the cheapest viable mix is multi-tenant SaaS by default, then single-tenant vendor-hosted, then a single-VM Docker Compose appliance as a last resort.

### Cited Findings
- GitLab Dedicated is single-tenant SaaS: fully isolated, in the customer's chosen AWS region, with each tenant in its own AWS account isolated from GitLab.com, run by GitLab, with nearly the full Self-Managed Ultimate feature set. Self-managed is a separate option where customers install and maintain GitLab themselves; some use an MSP. A staging environment is a second instance at extra cost. — [GitLab Dedicated docs](https://docs.gitlab.com/subscriptions/gitlab_dedicated/); [GitLab blog: how GitLab inspired Dedicated (2023)](https://about.gitlab.com/blog/building-gitlab-with-gitlabcom-how-gitlab-inspired-dedicated/); [GitLab Dedicated go-live guide, Nov 2026](https://about.gitlab.com/blog/gitlab-dedicated-a-go-live-guide/)
- GitLab's support handbook keeps separate troubleshooting tables for SaaS, Self-Managed and Dedicated, which shows the support overhead of three delivery models. — [GitLab support handbook](https://handbook.gitlab.com/handbook/support/workflows/saas_sm_cheatsheet/)
- Sentry self-hosted ships as Docker Compose. It needs at least 4 cores, 16 GB RAM and 20 GB disk; the RAM minimum was raised to 16 GB after memory problems. Support moved from a Discourse forum to GitHub Issues. The code is licensed FSL-1.0-Apache-2.0. — [getsentry/self-hosted releases](https://www.github.com/getsentry/self-hosted/releases?page=2); [Sentry self-hosted docs](https://docs.sentry.io/server/)

### Inferences
- Birdseye's stack (FastAPI, Postgres/PostGIS, Garage S3, Keycloak, plus speech-to-text and LLM inference, likely on GPU) is heavy for a customer VM, mainly because of the models. A self-hosted edition would need either a GPU box or CPU-only models, and either choice affects transcription and extraction quality.
- Kubernetes/Helm suits IOU IT shops but would be a burden for both the two developers and small co-ops. Ship self-hosted, if at all, as one hardened VM image or one Docker Compose bundle with a single upgrade command, signed images, an offline-update tarball, and a support window of N-1 versions only.
- One codebase serving every model works best if tenancy is a configuration choice (tenant_id everywhere) and the server can run with a single tenant.

### Gaps
- Not found: public figures on what self-hosted support costs Sentry, GitLab or Mattermost (headcount, revenue share). Mattermost was not researched.
- No examples found of utility-specific vendors shipping a VM appliance.

## 6. Data residency and tenant isolation (RLS vs schema-per-tenant vs deployment-per-tenant)

### Takeaway
No regulation found requires deployment-per-tenant for co-ops or municipal utilities. US-only hosting plus logical isolation meets what they ask for. Separate tenant accounts and per-tenant keys are the pattern used where stronger isolation is wanted (GitLab Dedicated; NERC's "entity holds keys" model). A sensible plan: shared Postgres with row-level security and per-tenant encryption keys for most customers, and a separate deployment for IOUs or CIP-sensitive customers.

### Cited Findings
- NERC's BCSI cloud encryption guideline treats an entity-held key as the way to keep the provider's access to BCSI under the entity's control. — [NERC BCSI Cloud Encryption guideline](https://www.nerc.com/comm/RSTC_Reliability_Guidelines/Security_Guideline_BCSI_Cloud_Encryption.pdf)
- GitLab Dedicated isolates each tenant in its own AWS account in a region the customer chooses. — [GitLab Dedicated docs](https://docs.gitlab.com/subscriptions/gitlab_dedicated/)

### Inferences
- Critical-care customer locations are sensitive personal data. Encrypt them at field level and limit them to roles that need them, whatever the tenancy model.
- Postgres RLS plus a tenant_id on every table, per-tenant S3 prefixes or buckets with separate keys, and one Keycloak realm per tenant (or per IOU) costs the least to run and still lets you move any tenant to its own deployment later.
- Data residency: host in US regions only, state this in the contract, and have a US-only subprocessor list that names the LLM and ASR providers.

### Gaps
- No utility-specific source found that states tenant-isolation requirements. State public-records and privacy laws affecting municipal utilities (customer medical-needs data) were not researched.

## 7. Storm-surge availability and cloud vs on-prem resilience

### Takeaway
No source in this session quantified the uptime or RTO utilities require during major storms. Vendors stress that storm managers and crews must reach the system from anywhere and that load peaks in storms. Since Birdseye is offline-first on the phone, the server can tolerate short outages. A cloud deployment in a region far from the storm avoids the main on-prem failure mode: the utility's own building, power or WAN going down.

### Cited Findings
- DOE's definition, quoted by GE Digital: resilience measures "do not prevent damage; rather they enable electric facilities to continue operating despite damage and/or promote a rapid return to normal operations." — [GE Digital blog](https://www.ge.com/digital/blog/national-preparedness-month-resiliency-face-hurricane-season)
- Oracle markets its OMS as built for storm-peak data volumes, with browser access from anywhere and a crew mobile app that reduces dependence on the central control room during storms (vendor claims). — [Oracle OMS](https://www.oracle.com/utilities/products/outage-management-system/)

### Inferences
- On-prem risk: a co-op's server room shares the storm's power and network failures. Generator fuel, flooded buildings and severed fiber or backhaul can take an on-prem dashboard offline exactly when it is needed. A hosted deployment in another region only needs the dispatcher's internet link, and dispatchers can relocate.
- Suggested targets for the SaaS (to validate with customers): about 99.9% monthly, with a tighter "storm mode" goal during declared events, RPO ≤ 5 minutes and RTO ≤ 1 hour through a warm standby in a second US region. Phones keep queuing offline, so a short server outage delays sync rather than losing data. Speech-to-text and LLM work queues during load peaks, so autoscale workers or let transcription lag while the raw audio and structured form are kept.
- Running inference on a hosted GPU gives elastic capacity in storms. An on-prem appliance would be sized for normal days and would saturate during an event.

### Gaps
- No utility after-action reports found documenting an OMS or GIS outage caused by a hurricane hitting the utility's data center, and no figures on ArcGIS Online availability during storms.
- No industry-standard RTO/RPO numbers for storm-restoration software were found. The targets above are suggestions, not sourced.
- Gas utilities (PHMSA and TSA pipeline security directives) were not researched.
