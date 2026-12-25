// The rules of schemas/template.schema.json, said in words, so a template is right before it is sent.
export const KINDS = { check: 'Tick', yes_no: 'Yes or no', text: 'Words', number: 'Number', choice: 'One of a list', photo: 'Photo' } as const;
export type ItemKind = keyof typeof KINDS;
export interface TemplateItem { id: string; text: string; kind: ItemKind; spoken?: string; required?: boolean; choices?: string[]; unit?: string; min?: number; max?: number }
export interface TemplateBody { intro?: string; items: TemplateItem[] }
export const ID = /^[a-z][a-z0-9_]{0,47}$/;

/** "Is the line dead?" → "is_the_line_dead", made different from the ids already taken. */
export function slug(text: string, taken: readonly string[] = []): string {
  const base = text.toLowerCase().normalize('NFKD').replace(/[^a-z0-9]+/g, '_').replace(/^[^a-z]+|_+$/g, '').slice(0, 40).replace(/_+$/, '') || 'item';
  for (let n = 1; ; n++) { const id = n === 1 ? base : `${base}_${n}`; if (!taken.includes(id)) return id; }
}

/** What is left out of an item because its kind has no use for it. */
export function tidy({ choices, unit, min, max, spoken, required, ...i }: TemplateItem): TemplateItem {
  return { ...i, text: i.text.trim(), ...(spoken?.trim() ? { spoken: spoken.trim() } : {}), ...(required === false ? { required } : {}),
    ...(i.kind === 'choice' ? { choices: (choices ?? []).map((c) => c.trim()).filter(Boolean) } : {}),
    ...(i.kind === 'number' ? { ...(unit?.trim() ? { unit: unit.trim() } : {}), ...(min !== undefined ? { min } : {}), ...(max !== undefined ? { max } : {}) } : {}) };
}

/** Every problem with a template, or an empty list when the server will take it. */
export function checkTemplate(b: TemplateBody): string[] {
  const bad: string[] = [], long = (s: string) => [...s].length;
  if (b.intro !== undefined && long(b.intro) > 1000) bad.push('The introduction is over 1,000 characters.');
  if (!b.items.length) bad.push('Add at least one item.');
  if (b.items.length > 100) bad.push('A template has at most 100 items.');
  b.items.forEach((i, n) => {
    const at = `Item ${n + 1}`;
    if (!i.text) bad.push(`${at} has no text.`); else if (long(i.text) > 300) bad.push(`${at}’s text is over 300 characters.`);
    if (i.spoken !== undefined && (!i.spoken || long(i.spoken) > 300)) bad.push(`${at}’s spoken text must be 1 to 300 characters.`);
    if (!ID.test(i.id)) bad.push(`${at}’s id must be lower case letters, digits and _, starting with a letter.`);
    else if (b.items.findIndex((o) => o.id === i.id) !== n) bad.push(`${at} has the same id as another item.`);
    if (i.kind === 'choice') {
      const c = i.choices ?? [];
      if (c.length < 2 || c.length > 20) bad.push(`${at} needs 2 to 20 choices.`);
      if (new Set(c).size !== c.length) bad.push(`${at} lists a choice twice.`);
      if (c.some((x) => !x || long(x) > 100)) bad.push(`${at}’s choices must be 1 to 100 characters each.`);
    } else if (i.choices) bad.push(`${at} isn’t a list, so it can’t have choices.`);
    if (i.kind === 'number') {
      if (i.unit !== undefined && (!i.unit || long(i.unit) > 20)) bad.push(`${at}’s unit must be 1 to 20 characters.`);
      if ([i.min, i.max].some((x) => x !== undefined && !Number.isFinite(x))) bad.push(`${at}’s limits must be numbers.`);
      else if (i.min !== undefined && i.max !== undefined && i.min > i.max) bad.push(`${at}’s lowest value is above its highest.`);
    } else if (i.unit !== undefined || i.min !== undefined || i.max !== undefined) bad.push(`${at} isn’t a number, so it can’t have a unit or limits.`);
  });
  return bad;
}
