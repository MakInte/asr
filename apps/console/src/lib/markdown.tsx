// Enough Markdown for a field guide. Raw HTML stays text, and links show their address without being followed.
import type { ReactNode } from 'react';

interface Text { kind: 'h' | 'p' | 'code' | 'quote'; level: number; text: string }
interface Items { kind: 'ul' | 'ol'; items: string[] }
export type Block = Text | Items | { kind: 'table'; rows: string[][] };

export function blocks(source: string): Block[] {
  const lines = source.replaceAll('\r\n', '\n').split('\n'), out: Block[] = [];
  const ITEM = /^\s*(?:[-*+]|(\d+)[.)])\s+(.*)$/;
  for (let i = 0; i < lines.length;) {
    const l = lines[i]!, h = /^(#{1,6})\s+(.*?)\s*#*$/.exec(l), item = ITEM.exec(l);
    if (!l.trim() || /^\s*([-*_])(\s*\1){2,}\s*$/.test(l)) { i++; continue; }
    if (h) { out.push({ kind: 'h', level: h[1]!.length, text: h[2]! }); i++; continue; }
    if (/^\s*```/.test(l)) { const body = []; for (i++; i < lines.length && !/^\s*```/.test(lines[i]!); i++) body.push(lines[i]); i++; out.push({ kind: 'code', level: 0, text: body.join('\n') }); continue; }
    if (item) {
      const items: string[] = [], kind = item[1] ? 'ol' : 'ul';
      for (; i < lines.length && lines[i]!.trim(); i++) { const m = ITEM.exec(lines[i]!); if (m) items.push(m[2]!); else items[items.length - 1] += ` ${lines[i]!.trim()}`; }
      out.push({ kind, items }); continue;
    }
    if (/^\s*\|/.test(l) && /^\s*\|?[\s:|-]+$/.test(lines[i + 1] ?? '')) {
      const rows: string[][] = [], cells = (s: string) => s.trim().replace(/^\||\|$/g, '').split('|').map((c) => c.trim());
      for (; i < lines.length && /^\s*\|/.test(lines[i]!); i++) if (!/^\s*\|?[\s:|-]+$/.test(lines[i]!)) rows.push(cells(lines[i]!));
      out.push({ kind: 'table', rows }); continue;
    }
    const quote = /^\s*>/.test(l), body = [];
    for (; i < lines.length && lines[i]!.trim() && !/^(#{1,6}\s|\s*```)/.test(lines[i]!) && (body.length === 0 || !ITEM.test(lines[i]!)); i++) body.push(lines[i]!.replace(/^\s*>\s?/, '').trim());
    out.push({ kind: quote ? 'quote' : 'p', level: 0, text: body.join(' ') });
  }
  return out;
}

const inline = (s: string): ReactNode[] => s.split(/(\*\*[^*]+\*\*|`[^`]+`|\*[^*\s][^*]*\*|\[[^\]]+\]\([^)\s]+\))/).map((t, i) => {
  if (/^\*\*/.test(t)) return <strong key={i}>{t.slice(2, -2)}</strong>;
  if (/^`/.test(t)) return <code key={i} className="font-mono">{t.slice(1, -1)}</code>;
  if (/^\*./.test(t)) return <em key={i}>{t.slice(1, -1)}</em>;
  const link = /^\[([^\]]+)\]\(([^)]+)\)$/.exec(t);
  return link ? `${link[1]} (${link[2]})` : t;
});
const plain = (s: string) => s.replace(/[*`_#>|]/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
/** Whether a piece of the guide is (part of) the quoted words. */
export const quoted = (piece: string, quote?: string) => { if (!quote) return false; const a = plain(piece), b = plain(quote); return a.length > 0 && (a.includes(b) || (a.length > 12 && b.includes(a))); };

const HEAD = ['text-headline-md', 'text-title-md', 'text-label-lg'];
export function Markdown({ source, quote }: { source: string; quote?: string }) {
  const hit = (s: string) => (quoted(s, quote) ? { 'data-quoted': true, className: 'bg-warning-container text-on-warning-container rounded-sm' } : {});
  return (
    <div className="flex flex-col gap-gutter-sm font-body text-body-md">{blocks(source).map((b, i) => {
      if ('items' in b) { const L = b.kind; return <L key={i} className={L === 'ul' ? 'list-disc pl-gutter-lg' : 'list-decimal pl-gutter-lg'}>{b.items.map((t, n) => <li key={n}><span {...hit(t)}>{inline(t)}</span></li>)}</L>; }
      if ('rows' in b) return <div key={i} className="overflow-x-auto" tabIndex={0} role="region" aria-label="Table"><table className="border border-light-outline-variant"><tbody>{b.rows.map((r, y) => <tr key={y}>{r.map((c, x) => { const T = y ? 'td' : 'th'; return <T key={x} className="border border-light-outline-variant px-gutter-sm py-gutter-xs text-left">{inline(c)}</T>; })}</tr>)}</tbody></table></div>;
      if (b.kind === 'h') { const H = `h${Math.min(6, b.level + 2)}` as 'h3'; return <H key={i} className={`font-headline ${HEAD[Math.min(2, b.level - 1)]}`}>{inline(b.text)}</H>; }
      if (b.kind === 'code') return <pre key={i} tabIndex={0} className="overflow-x-auto rounded bg-light-surface-container-low p-gutter-sm font-mono text-mono-sm">{b.text}</pre>;
      return <p key={i} className={b.kind === 'quote' ? 'border-l-2 border-light-outline pl-gutter-md' : ''}><span {...hit(b.text)}>{inline(b.text)}</span></p>;
    })}</div>
  );
}
