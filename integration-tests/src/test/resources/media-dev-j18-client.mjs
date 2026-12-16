import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { runJ18ClientCli } from "../../../../scripts/lib/media-dev-j18-client.mjs";

export * from "../../../../scripts/lib/media-dev-j18-client.mjs";

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  runJ18ClientCli();
}
