import assert from 'node:assert/strict';
import { afterEach, mock, test } from 'node:test';
import { CompanionError } from '../lib/protocol.js';
import { Transfer } from '../lib/transfer.js';

const PHONE = { address: 'one:1' };
const PASS = { text: 'https://a.example' };
const flush = async () => { for (let i = 0; i < 20; i += 1) await Promise.resolve(); };
afterEach(() => mock.timers.reset());

/** `answers` are returned by send one after another, the last one again and again. */
function setup(...answers) {
  mock.timers.enable({ apis: ['setTimeout'] });
  const rig = { sent: [], states: [] };
  rig.transfer = new Transfer({
    send: async (what, { signal, connected }) => {
      rig.sent.push({ ...what, signal, connected });
      const answer = answers.length > 1 ? answers.shift() : answers[0];
      if (answer instanceof Error) throw answer;
      if (answer === 'received') connected();
      return answer === 'hang' ? new Promise(() => {}) : answer;
    },
    changed: () => rig.states.push(`${rig.transfer.state} ${rig.transfer.reason}`.trim()),
  });
  return rig;
}

test('waits for the phone and delivers the same transfer once', async () => {
  const { transfer, sent, states } = setup('unreachable', 'busy', 'busy', 'received');
  transfer.start(PASS, PHONE);
  for (let i = 0; i < 6; i += 1) {
    await flush();
    mock.timers.tick(2000);
  }
  assert.deepEqual(states, ['sending', 'waiting unreachable', 'waiting busy', 'sending', 'sent']);
  assert.equal(sent.length, 4);
  assert.equal(new Set(sent.map(({ transferId }) => transferId)).size, 1);
  assert.equal(transfer.busy, false);
});

test('sending again is a new transfer, trying again is not', async () => {
  const { transfer, sent, states } = setup(new CompanionError('unrecognized'), 'received');
  transfer.start(PASS, PHONE);
  await flush();
  assert.deepEqual(states, ['sending', 'error unrecognized']);
  transfer.resume(PASS, { ...PHONE, address: 'one:2' });
  await flush();
  transfer.start(PASS, PHONE);
  await flush();
  assert.deepEqual(sent.map(({ phone }) => phone.address), ['one:1', 'one:2', 'one:1']);
  assert.equal(sent[0].transferId, sent[1].transferId);
  assert.notEqual(sent[1].transferId, sent[2].transferId);
});

test('nothing happens after Stop, not even a late answer', async () => {
  const { transfer, sent } = setup('unreachable');
  transfer.start(PASS, PHONE);
  transfer.stop();
  await flush();
  mock.timers.tick(10_000);
  await flush();
  assert.equal(sent.length, 1);
  assert.equal(sent[0].signal.aborted, true);
  assert.equal(transfer.state, 'idle');
});

test('a page that is seen again tries at once, but never twice at the same time', async () => {
  const { transfer, sent } = setup('unreachable', 'hang');
  transfer.start(PASS, PHONE);
  await flush();
  transfer.wake();
  transfer.wake();
  await flush();
  assert.equal(sent.length, 2);
  assert.equal(transfer.state, 'waiting');
  sent[1].connected();
  assert.equal(transfer.state, 'sending');
});

test('unknown problems are told apart from what the user can act on', async () => {
  for (const [answer, reason] of [['too_large', 'too_large'], ['unsupported', 'unsupported'], ['rejected', 'protocol'],
    [new Error('bug'), 'protocol']]) {
    const { transfer } = setup(answer);
    transfer.start(PASS, PHONE);
    await flush();
    assert.deepEqual([transfer.state, transfer.reason], ['error', reason]);
    mock.timers.reset();
  }
});

test('says that it waits if the phone does not answer at once', async () => {
  const { transfer, sent, states } = setup('hang');
  transfer.start(PASS, PHONE);
  mock.timers.tick(1000);
  assert.deepEqual(states, ['sending', 'waiting unreachable']);
  sent[0].connected();
  transfer.stop();
  sent[0].connected(); // Too late.
  assert.deepEqual(states.slice(2), ['sending', 'idle']);
  // A slow upload is not mistaken for silence.
  transfer.start(PASS, PHONE);
  sent[1].connected();
  mock.timers.tick(5000);
  assert.equal(transfer.state, 'sending');
});
