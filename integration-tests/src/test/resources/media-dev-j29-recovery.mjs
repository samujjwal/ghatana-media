/** The isolated launcher issues its own OIDC token. Keep it off argv and out of the checkpoint. */
import { readFileSync } from 'node:fs';
import { selectWorkspace } from '../../../../deploy/local-dev/capture-video-owner.mjs';
import { runRecovery } from '../../../../deploy/local-dev/capture-session-recovery.mjs';

const { tenant, token, origin } = JSON.parse(readFileSync(0, 'utf8'));
await runRecovery(process.argv.slice(2), () => selectWorkspace({ tenant }, token, origin));
