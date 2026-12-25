import { expect, it } from 'vitest';
import { receipt } from '../src/screens/message.tsx';
import { bundles } from '../src/screens/notify.tsx';

it('says how far a message got', () => {
  const none = { delivered_at: null, spoken_at: null, acknowledged_at: null, ack_via: null }, at = '2026-12-18T10:00:00Z';
  expect(receipt(none).text).toBe('Not on the phone yet');
  expect(receipt({ ...none, delivered_at: at }).text).toBe('On the phone, not read aloud yet');
  expect(receipt({ ...none, delivered_at: at, spoken_at: at }).text).toBe('Read aloud, no answer yet');
  expect(receipt({ ...none, delivered_at: at, acknowledged_at: at, ack_via: 'button' }).text).toBe('Acknowledged by button');
});

it('sends one message per different text', () => {
  expect(bundles([{ user_id: 'b', text: 'Stay clear' }, { user_id: 'c', text: 'Come here' }, { user_id: 'a', text: ' Stay clear ' }]))
    .toEqual([{ text: 'Stay clear', ids: ['a', 'b'] }, { text: 'Come here', ids: ['c'] }]);
});
