// The asset someone clicked on the map (§7.1): what it is, what feeds it, and every open fault on it or below it.
import { useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { count, faultName, words } from '../lib/format.ts';
import { StatusBadge, SeverityBadge } from '../ui/fault-bits.tsx';
import { Button, Icon, Loaded, Mono } from '../ui/kit.tsx';

export function AssetPanel({ id, onClose, onFault, onAsset }: { id: string; onClose: () => void; onFault: (id: string) => void; onAsset: (id: string) => void }) {
  const { hazardName, can } = useApp();
  const asset = useGet('/assets/{asset_id}', { params: { asset_id: id } });
  const faults = useGet('/assets/{asset_id}/faults', { params: { asset_id: id }, enabled: can('fault.read') });
  return (
    <section aria-label="Asset" className="surface-in order-first lg:order-none lg:self-end lg:max-h-[62%] lg:w-[480px] lg:mx-auto min-w-0 overflow-y-auto rounded bg-light-surface-container-lowest border border-light-outline-variant p-gutter-md flex flex-col gap-gutter-sm">
      <Loaded query={asset} what="the asset">{(a) => { const p = a.properties; return <>
        <header className="flex items-start justify-between gap-gutter-sm pb-gutter-sm border-b border-light-outline-variant">
          <div><Mono>{words(p.asset_type).toUpperCase()}{p.name && p.name !== p.external_id && ` · ${p.external_id}`}</Mono><h2 className="font-headline text-headline-md">{p.name ?? p.external_id}</h2></div>
          <Button small aria-label="Close" onClick={onClose}><Icon name="close" className="text-title-md" /></Button>
        </header>
        <p className="font-body text-body-sm text-light-on-surface-variant">
          {a.parent ? <>Fed by <button type="button" onClick={() => onAsset(a.parent!.id!)} className="text-light-secondary underline">{a.parent.name ?? a.parent.external_id}</button>. </> : null}
          {a.children > 0 && `${count(a.children)} ${a.children === 1 ? 'asset' : 'assets'} directly below it. `}
          {a.customers?.count != null ? `${count(a.customers.count)} customers (${a.customers.source}, ${a.customers.as_of}). ` : a.customers_below ? `${count(a.customers_below)} customers below it. ` : ''}
          {p.retired && 'Retired: it is no longer in the register. '}{p.attribution && `Source: ${p.attribution}.`}
        </p>
      </>; }}</Loaded>
      {can('fault.read') && <Loaded query={faults} what="its faults">{(d) => <>
        <div className="flex items-center justify-between"><h3 className="font-label text-label-sm text-light-on-surface-variant uppercase">Open faults on it or below it</h3><Mono>{d.faults.length}</Mono></div>
        <ul aria-label="Open faults here" className="flex flex-col gap-gutter-xs">{d.faults.slice(0, 50).map((f) => <li key={f.id} className="flex items-center justify-between gap-gutter-sm px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant">
          <button type="button" onClick={() => onFault(f.id)} className="text-left hover:underline"><span className="block font-title text-title-md">{hazardName(f.hazard_type)}</span><Mono>{faultName(f.id)}{f.depth > 0 && ' · BELOW IT'}</Mono></button>
          <span className="flex gap-gutter-xs"><SeverityBadge severity={f.severity} /><StatusBadge status={f.status} /></span></li>)}</ul>
        {!d.faults.length && <p className="font-body text-body-sm text-light-on-surface-variant">None.</p>}
        {d.faults.length > 50 && <p className="font-body text-body-sm text-light-on-surface-variant">The nearest 50 of {count(d.faults.length)} are listed.</p>}
      </>}</Loaded>}
    </section>
  );
}
