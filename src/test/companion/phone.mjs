// Starts the Java phone harness. Expects its classes in PASSCATCHER_TEST_CLASSES.
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';

export async function startPhone(address = '127.0.0.1') {
  const java = spawn('java', ['-Xmx128m', '-cp', process.env.PASSCATCHER_TEST_CLASSES,
    'dev.alessioc42.passcatcher.CompanionHarness', address], { stdio: ['pipe', 'pipe', 'inherit'] });
  const lines = createInterface({ input: java.stdout })[Symbol.asyncIterator]();
  let queue = Promise.resolve();
  const ask = (command) => (queue = queue.then(async () => {
    java.stdin.write(`${command}\n`);
    const { value, done } = await lines.next();
    if (done) throw new Error('Phone harness exited');
    return JSON.parse(value);
  }));
  const { port } = await ask('port');
  return { ask, port, address: `${address}:${port}`, stop: () => java.kill() };
}
