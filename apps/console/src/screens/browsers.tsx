import { apiSend, type Schemas } from '../api/client.ts';
import { signOutForGood } from '../auth/session.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { clock, full } from '../lib/format.ts';
import { Badge, Button, Card, CardHeader, ErrorNote, Loaded, Mono } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

/** Each browser holds its own signing key. Removing one signs that browser out within seconds. */
export default function BrowsersScreen() {
  const q = useGet('/web-keys');
  const drop = useSend((k: Schemas['WebKey']) => apiSend('DELETE', `/web-keys/${k.id}`), ['/web-keys']);
  const leave = useSend((k: Schemas['WebKey']) => signOutForGood(() => apiSend('DELETE', `/web-keys/${k.id}`)), []);
  return (
    <Page title="Signed-in browsers">
      <Card label="Signed-in browsers" className="max-w-3xl p-gutter-md flex flex-col gap-gutter-sm">
        <CardHeader title="Signed-in browsers" icon="shield_person" />
        <p className="font-body text-body-md">Every browser you use has its own key. Remove one you don’t recognize or no longer use.</p>
        <ErrorNote error={drop.error ?? leave.error} />
        <Loaded query={q} what="browsers">{({ keys }) => <ul className="flex flex-col gap-gutter-sm">{keys.filter((k) => !k.revoked_at).map((k) => (
          <li key={k.id} className="flex items-center justify-between gap-gutter-md rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm">
            <span className="min-w-0"><span className="flex items-center gap-gutter-sm font-title text-title-md">{k.label}{k.current && <Badge tone="success">This browser</Badge>}</span><Mono title={full(k.created_at)}>Added {new Date(k.created_at).toLocaleDateString('en-US')}{k.last_used_at && ` · last used ${new Date(k.last_used_at).toLocaleDateString('en-US')} ${clock(k.last_used_at)}`}</Mono></span>
            {k.current ? <Button small disabled={leave.isPending} onClick={() => leave.mutate(k)}>Remove and sign out</Button> : <Button small disabled={drop.isPending} onClick={() => drop.mutate(k)}>Remove</Button>}
          </li>))}</ul>}</Loaded>
      </Card>
    </Page>
  );
}
