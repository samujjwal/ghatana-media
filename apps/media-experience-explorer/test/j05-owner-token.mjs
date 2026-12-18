import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

// The caller captures stdout privately and passes the token only to the browser.
const owner = JSON.parse(readFileSync(process.env.MEDIA_J05_OWNER_FILE, 'utf8'));
assert.equal(owner.username, process.env.MEDIA_J05_OWNER_USERNAME);
assert.equal(owner.issuer, issuer);
assert.equal(owner.clientId, client);
assert.equal(owner.tenant, 'media-local');
process.stdout.write(await signIn(owner));
