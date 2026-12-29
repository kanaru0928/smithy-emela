import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { createServer } from "node:http";

const sent = [];
const server = createServer(async (request, response) => {
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  const bytes = Buffer.concat(chunks);
  sent.push([request.url, bytes.toString("hex")]);
  response.setHeader("Smithy-Protocol", "rpc-v2-cbor");
  response.end(bytes);
});
server.listen(0, "127.0.0.1");
await once(server, "listening");
try {
  const endpoint = `http://127.0.0.1:${server.address().port}`;
  const client = spawn("emela", ["run", process.argv[2]], {
    stdio: "inherit",
    env: { ...process.env, TEST_ENDPOINT: endpoint },
    timeout: 30000,
  });
  const [code] = await once(client, "exit");
  assert.equal(code, 0);
  assert.deepEqual(sent, [
    ["/files", "00ff80"],
    ["/service/Store/operation/Send", "a46763726561746564c1fb3ff400000000000064646174614300ff80636b6579614164746167738261786179"],
  ]);
} finally {
  server.close();
}
