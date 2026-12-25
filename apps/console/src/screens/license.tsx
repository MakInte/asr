// What the license says, and the two things done on the server itself: installing one and making a support bundle (§7.21).
import { type Schemas } from '../api/client.ts';
import { useGet } from '../api/hooks.ts';
import { count, words } from '../lib/format.ts';
import { CopyLine, shortDate } from '../ui/forms.tsx';
import { Badge, Card, CardHeader, Loaded, Mono, type Tone } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

const STATES: Record<Schemas['Licence']['state'], [string, Tone, string]> = {
  valid: ['Valid', 'success', 'The license is in order.'], expiring: ['Expires soon', 'warning', 'Ask your vendor for a new license before it ends.'],
  expired: ['Expired', 'error', 'Ask your vendor for a new license.'], missing: ['None installed', 'warning', 'No license is installed on this server.'],
  invalid: ['Not valid', 'error', 'The installed file isn’t a license this server can trust. Install it again, or ask your vendor for a new one.'], other_install: ['For another server', 'error', 'The installed license was made for a different server.'],
};
const day = (d: string | null) => (d ? shortDate(`${d}T12:00:00`) : 'Not stated');

export default function LicenseScreen() {
  const q = useGet('/licence');
  return (
    <Page title="License and support" right={<LiveChip />}>
      <Card label="License">
        <Loaded query={q} what="the license">{(l) => { const [text, tone, say] = STATES[l.state]; return <>
          <CardHeader title="License" icon="workspace_premium" right={<Badge tone={tone}>{text}</Badge>} />
          <p className="font-body text-body-md">{say} Rscribe never locks anyone out over a license: reporting and dispatch keep working.</p>
          {l.id && <dl className="grid grid-cols-[auto_1fr] gap-x-gutter-lg gap-y-gutter-xs font-body text-body-md">
            {([['Licensed to', l.licensee ?? 'Not stated'], ['License id', <Mono key="i">{l.id}</Mono>], ['Issued', day(l.issued_at)], ['Expires', l.days_left === null ? day(l.expires_at) : `${day(l.expires_at)} (${l.days_left < 0 ? `${count(-l.days_left)} days ago` : `${count(l.days_left)} days left`})`],
              ['People', l.users === null ? 'No number stated' : `${count(l.users)}, for information only`], ['Features', l.features.length ? l.features.map(words).join(', ') : 'None listed']] as const).map(([k, v]) => <div key={k} className="contents"><dt className="font-label text-label-lg">{k}</dt><dd>{v}</dd></div>)}
          </dl>}
        </>; }}</Loaded>
        <p className="font-body text-body-md">A license is installed on the server:</p><CopyLine label="Command to install a license" text="birdseye licence install FILE" />
      </Card>
      <Card label="Support bundle">
        <CardHeader title="Support bundle" icon="help" />
        <p className="font-body text-body-md">If your vendor needs to find a fault, make a bundle on the server and send it to them yourself. Nothing leaves the server on its own.</p>
        <CopyLine label="Command to make a support bundle" text="birdseye support-bundle OUT.zip" />
        <p className="font-body text-body-md">It lists what it holds and asks before it writes anything:</p>
        <ul className="list-disc pl-gutter-lg font-body text-body-md"><li>The end of each service’s log</li><li>Versions and settings, with every password and key replaced</li><li>Counts: waiting jobs, the last day’s recordings by state, processing times and the database’s size</li></ul>
        <p className="font-body text-body-md">Names, contact details, transcripts, locations and file names of audio and photos are removed.</p>
      </Card>
    </Page>
  );
}
