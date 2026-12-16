import { request } from 'node:http';

// The built-in fetch headers deadline can expire before authorized CPU inference
// finishes. Use one bounded request, no redirect and no automatic resubmission.
export function postGrounded(headers, body) {
  return postInstalledInference('/dev/v1/grounded-answers', headers, body);
}

export function postInstalledInference(path, headers, body) {
  if (!/^\/dev\/v1\/(?:grounded-answers|vision\/tracks|region-edits\/lineages\/[A-Za-z0-9._:-]{1,128}\/edits)$/u.test(path))
    throw new Error('Unsupported installed inference route');
  return new Promise((resolve, reject) => {
    const req = request({
      hostname: '127.0.0.1', port: 18090, path,
      method: 'POST', headers: { ...headers, 'Content-Length': Buffer.byteLength(body) },
      signal: AbortSignal.timeout(1_200_000), agent: false,
    }, response => {
      const chunks = [];
      let size = 0;
      response.on('error', reject);
      response.on('data', chunk => {
        size += chunk.length;
        if (size > 32 * 1024 * 1024) {
          response.destroy(new Error('Grounded response exceeds limit'));
          return;
        }
        chunks.push(chunk);
      });
      response.on('end', () => {
        if (!response.complete) return reject(new Error('Incomplete grounded response'));
        resolve(new Response(Buffer.concat(chunks), { status: response.statusCode }));
      });
    });
    req.on('error', reject);
    req.end(body);
  });
}
