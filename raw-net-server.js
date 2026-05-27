const net = require('node:net');

const port = Number(process.env.PORT || process.argv[2] || 3000);
let count = 0;

const server = net.createServer(socket => {
  socket.on('data', data => {
    count += 1;
    console.log(`--- request chunk ${count} from ${socket.remoteAddress}:${socket.remotePort} ---`);
    console.log(data.toString('utf8').replace(/\r/g, '\\r').replace(/\n/g, '\\n\n'));
    socket.destroy();
  });
});

server.listen(port, () => {
  const address = server.address();
  console.log(`Raw TCP test server listening on ${address.address}:${address.port}`);
});
