import readline from 'node:readline';

const send = value => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', ...value }) + '\n');
const info = { 'api-version': 1, 'store/id': 'fixture-store', 'active-installation': { revision: 0 } };
send({ method: 'harness.ready', params: info });
readline.createInterface({ input: process.stdin }).on('line', line => {
  const request = JSON.parse(line);
  const reply = result => send({ id: request.id, result });
  switch (request.method) {
    case 'system.info': reply(info); break;
    case 'system.shutdown': reply({ status: 'closing' }); setTimeout(() => process.exit(0), 25); break;
    case 'fixture.exit': process.exit(7); break;
    case 'fixture.wait': break;
    case 'fixture.stream':
      for (let index = 1; index <= 300; index++) {
        send({ method: 'harness.event', params: { 'session/id': 's', event: { 'event/seq': index, text: 'x'.repeat(8192) } } });
      }
      reply({ pid: process.pid });
      break;
    case 'fixture.slow': setTimeout(() => reply({ pid: process.pid, value: request.params.value }), 50); break;
    default:
      send({ method: 'harness.event', params: { 'session/id': 's', event: { 'event/type': 'fixture/event' } } });
      reply({ pid: process.pid, value: request.params?.value });
  }
});
