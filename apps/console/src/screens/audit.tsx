// The audit log for records officers (§7.20): export, checkpoints and daily anchor files. Checking them is the offline tool's job.
import { useRef, useState } from 'react';
import { apiFetch, buildPath } from '../api/client.ts';
import { download, save, useGet } from '../api/hooks.ts';
import { count, full } from '../lib/format.ts';
import { CopyLine, Field, shortDate, Table } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, ErrorNote, Input, Loaded, Mono, Segments } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

const PAGE = 10_000, ROWS = 25;

export default function AuditScreen() {
  return <Page title="Audit" right={<LiveChip />}><Export /><Anchors /><Checkpoints /><Verify /></Page>;
}

function Export() {
  const [format, setFormat] = useState<'jsonl' | 'syslog'>('jsonl'), [after, setAfter] = useState('0'), [busy, setBusy] = useState<string | null>(null), [error, setError] = useState<unknown>(null), [said, setSaid] = useState('');
  const stop = useRef(false), n = Number(after), bad = !Number.isInteger(n) || n < 0 || !after.trim();
  // The verifier needs every event in one file, and the server gives at most 10,000 at a time.
  const run = async () => {
    stop.current = false; setError(null); setSaid(''); setBusy('Starting…');
    try {
      const parts: Blob[] = []; let last = n, total = 0;
      for (let more = true; more && !stop.current;) {
        const r = await apiFetch(buildPath('/audit/events', {}, { after_seq: last, limit: PAGE, format })), text = await r.text(), rows = text.split('\n').length - 1, to = Number(r.headers.get('Fv-Last-Seq') ?? last);
        if (rows) parts.push(new Blob([text]));
        total += rows; more = rows === PAGE && to > last; last = to; setBusy(`${count(total)} events so far…`);
      }
      if (stop.current) setSaid('Stopped. Nothing was saved.');
      else if (!total) setSaid(`There is nothing after event ${n}.`);
      else { save(new Blob(parts), `audit-events-${n + 1}-${last}.${format === 'jsonl' ? 'jsonl' : 'log'}`); setSaid(`Saved ${count(total)} events, up to number ${last}.`); setAfter(String(last)); }
    } catch (e) { setError(e); } finally { setBusy(null); }
  };
  return (
    <Card label="Export events">
      <CardHeader title="Export events" icon="cloud_download" />
      <div className="flex flex-wrap items-end gap-gutter-md">
        <div className="flex flex-col gap-gutter-xs font-label text-label-lg">Format<Segments label="Format" value={format} onChange={setFormat} options={[['jsonl', 'JSON lines'], ['syslog', 'Syslog']]} /></div>
        <Field label="After event number"><Input type="number" min={0} value={after} aria-invalid={bad} onChange={(e) => setAfter(e.target.value)} /></Field>
        {busy ? <Button onClick={() => { stop.current = true; }}>Stop</Button> : <Button kind="primary" icon="download" disabled={bad} onClick={run}>Export</Button>}
        {n > 0 && !busy && <Button onClick={() => setAfter('0')}>Start from the beginning</Button>}
      </div>
      <p className="font-body text-body-sm text-light-on-surface-variant">0 gives the whole log, which the checking tool needs, as JSON lines. A higher number gives only what came after it. The export itself is recorded in the log.</p>
      {(busy || said) && <p role="status" className="font-body text-body-md">{busy ?? said}</p>}
      <ErrorNote error={error} />
    </Card>
  );
}

function Anchors() {
  const [limit, setLimit] = useState(7), [error, setError] = useState<unknown>(null);
  const q = useGet('/audit/anchors', { query: { limit }, keep: true });
  return (
    <Card label="Daily anchor files">
      <CardHeader title="Daily anchor files" icon="lock" />
      <p className="font-body text-body-md">Each file is signed and covers one day’s checkpoints. Keep a copy off this server: it is what shows later that nobody changed the log.</p>
      <ErrorNote error={error} />
      <Loaded query={q} what="the anchor files">{({ anchors }) => <>
        <Table label="Anchor files" head={['Day (UTC)', 'Checkpoints', 'Made', '']} empty={!anchors.length && 'None yet. The first is made just after midnight UTC.'}>{anchors.map((a) => (
          <tr key={a.day}><td className="font-label text-label-lg">{shortDate(`${a.day}T12:00:00`)}</td><td>{a.checkpoints}</td><td>{full(a.made_at)}</td><td><Button small icon="download" aria-label={`Download the file for ${a.day}`} onClick={() => { setError(null); download(`/audit/anchors/${a.day}`, `audit-anchor-${a.day}.jws`).catch(setError); }}>Download</Button></td></tr>))}</Table>
        {anchors.length === limit && limit < 400 && <Button small className="self-start" onClick={() => setLimit(400)}>Show up to 400 days</Button>}
      </>}</Loaded>
    </Card>
  );
}

function Checkpoints() {
  const [before, setBefore] = useState<number | undefined>();
  const q = useGet('/audit/checkpoints', { query: { order: 'desc', before_seq: before, limit: ROWS }, keep: true });
  return (
    <Card label="Checkpoints">
      <Loaded query={q} what="the checkpoints">{({ checkpoints: list, tsa_certificate: cert }) => <>
        <CardHeader title="Checkpoints" icon="policy" right={cert && <Button small icon="download" onClick={() => save(new Blob([cert], { type: 'application/x-pem-file' }), 'tsa.pem')}>Time-stamp certificate</Button>} />
        <p className="font-body text-body-md">Every 15 minutes the server seals the events since the last checkpoint. A time-stamped one also proves when.</p>
        <Table label="Checkpoint list" head={['Number', 'Events', 'Made', 'Time-stamp', 'Merkle root']} empty={!list.length && 'No checkpoints yet.'}>{list.map((c) => (
          <tr key={c.seq}><td className="font-label text-label-lg">{c.seq}</td><td>{c.first_seq}–{c.last_seq}</td><td>{full(c.at)}</td><td><Badge tone={c.tst ? 'success' : 'warning'}>{c.tst ? 'Time-stamped' : 'None'}</Badge></td><td><Mono className="break-all">{c.merkle_root}</Mono></td></tr>))}</Table>
        <div className="flex gap-gutter-sm">{before !== undefined && <Button small onClick={() => setBefore(undefined)}>Newest</Button>}{list.length === ROWS && list.at(-1)!.seq > 1 && <Button small onClick={() => setBefore(list.at(-1)!.seq)}>Older</Button>}</div>
      </>}</Loaded>
    </Card>
  );
}

function Verify() {
  return (
    <Card label="Check the log yourself">
      <CardHeader title="Check the log yourself" icon="fact_check" />
      <p className="font-body text-body-md">This page doesn’t judge the log. The checking tool does, on any computer with Python 3.10 or newer and its cryptography package, with no network. It comes with the release, as tools/birdseye-verify.py.</p>
      <ol className="list-decimal pl-gutter-lg font-body text-body-md flex flex-col gap-gutter-xs"><li>Export the whole log as JSON lines, from event 0.</li><li>Download the anchor file for the last day you want to check, and the time-stamp certificate.</li><li>Run this next to those files, with your files’ names:</li></ol>
      <CopyLine label="Command to check the log" text="python3 birdseye-verify.py audit --events EVENTS.jsonl --anchor audit-anchor-DAY.jws --tsa-cert tsa.pem" />
    </Card>
  );
}
