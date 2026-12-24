/** A name that begins like a formula gets an apostrophe, so a spreadsheet shows it and never runs it. */
const cell = (v: string | number | null | undefined) => { let s = String(v ?? ''); if (typeof v === 'string' && /^[=+\-@\t\r]/.test(s)) s = `'${s}`; return /[",\n\r]/.test(s) ? `"${s.replaceAll('"', '""')}"` : s; };
export const csv = (rows: readonly (readonly (string | number | null | undefined)[])[]): string => rows.map((l) => l.map(cell).join(',')).join('\r\n') + '\r\n';
