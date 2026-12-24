// What the flow tests share: a fresh invented storm in a real browser for each test, and a check of the API contract after it.
import assert from 'node:assert/strict';
import { afterEach, beforeEach } from 'node:test';
import { mkdirSync } from 'node:fs';
import { flt } from '../demo/world.mjs';
import { open } from './browser.mjs';

export const dir = new URL('shots/', import.meta.url).pathname;
mkdirSync(dir, { recursive: true });
export let t, page;
export const start = async (o) => { t = await open(o); page = t.page; page.setDefaultTimeout(8000); };
export const button = (name, within = page) => within.getByRole('button', { name });
export const wrote = (method, path) => t.demo.log.writes.filter((w) => w.method === method && path.test(w.path));
export const until = async (f, what) => { for (let i = 0; i < 80; i++) { const v = await f(); if (v) return v; await page.waitForTimeout(100); } assert.fail(`never happened: ${what}`); };
export const fault = (n) => t.demo.world.faults.find((f) => f.id === flt(n));
beforeEach(() => { t = null; });
afterEach(async () => { const p = t?.demo.log.problems ?? []; await t?.close(); assert.deepEqual(p, [], 'the API contract'); });
