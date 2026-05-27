const http = require('node:http');

const port = Number(process.env.PORT || process.argv[2] || 18080);
const scenarios = new Map();

function scenarioState(id) {
  if (!scenarios.has(id)) {
    scenarios.set(id, { failure: 'http-408-then-200', records: [] });
  }
  return scenarios.get(id);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on('data', chunk => chunks.push(chunk));
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

function b64(value) {
  return Buffer.from(value || '', 'utf8').toString('base64');
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, `http://${req.headers.host || '127.0.0.1'}`);

  if (req.method === 'POST' && url.pathname === '/__reset') {
    const scenario = url.searchParams.get('scenario');
    const failure = url.searchParams.get('failure') || 'http-408-then-200';
    if (!scenario) {
      res.writeHead(400).end('missing scenario');
      return;
    }
    scenarios.set(scenario, { failure, records: [] });
    res.writeHead(204).end();
    return;
  }

  if (req.method === 'GET' && url.pathname === '/__records') {
    const scenario = url.searchParams.get('scenario');
    const state = scenarioState(scenario);
    const body = state.records
      .map(record => [
        b64(record.requestLine),
        b64(record.networkAttempt),
        b64(record.idempotencyKey),
        b64(record.body),
      ].join('\t'))
      .join('\n');
    res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' }).end(body);
    return;
  }

  if (req.method !== 'POST' || url.pathname !== '/submit') {
    res.writeHead(404).end('not found');
    return;
  }

  const body = await readBody(req);
  const scenario = req.headers['x-scenario-id'] || 'default';
  const state = scenarioState(scenario);
  state.records.push({
    requestLine: `${req.method} ${url.pathname} HTTP/${req.httpVersion}`,
    networkAttempt: req.headers['x-client-network-attempt'] || '',
    idempotencyKey: req.headers['idempotency-key'] || '',
    body,
  });

  if (state.records.length === 1) {
    if (state.failure === 'close-before-response') {
      req.socket.destroy();
      return;
    }

    res.writeHead(408, {
      'Content-Type': 'application/json',
      'Connection': 'close',
    }).end('{"status":"timeout"}');
    return;
  }

  res.writeHead(200, {
    'Content-Type': 'application/json',
    'Connection': 'close',
  }).end('{"status":"accepted"}');
});

server.listen(port, '127.0.0.1', () => {
  console.log(`Node test server listening at http://127.0.0.1:${port}`);
});
