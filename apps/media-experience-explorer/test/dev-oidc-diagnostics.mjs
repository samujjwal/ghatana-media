import { homedir } from "node:os";

const runtimeSecrets = new Set();
const SECRET_ENVIRONMENT_KEY = /(?:PASSWORD|TOKEN|SECRET|(?:^|_)(?:OWNER|REMOVED|OTHER_TENANT)_USER$|_TENANT$|AUTH(?:ORIZATION)?[_-]?CODE|PKCE[_-]?STATE)/iu;
const SECRET_ASSIGNMENT = /(["']?)(access[_-]?token|refresh[_-]?token|id[_-]?token|authorization|proxy-authorization|cookie|set-cookie|password|client[_-]?secret|code[_-]?verifier|code[_-]?challenge|authorization[_-]?code|auth[_-]?code|code|state|session[_-]?state|ticket)(\1\s*[:=]\s*)(?:"([^"]*)"|'([^']*)'|([^\s,;}&]+))/giu;
const URL_PATTERN = /\bhttps?:\/\/[^\s"'<>]+/giu;

export function registerDiagnosticSecret(value) {
  if (typeof value === "string" && value.length >= 3) runtimeSecrets.add(value);
}

function environmentSecrets() {
  return Object.entries(process.env)
    .filter(([name, value]) => value && SECRET_ENVIRONMENT_KEY.test(name))
    .map(([, value]) => value);
}

function redactKnownSecrets(text, extras = []) {
  const secrets = new Set([...environmentSecrets(), ...runtimeSecrets, ...extras]);
  for (const secret of secrets) {
    if (typeof secret !== "string" || secret.length < 3) continue;
    const encoded = encodeURIComponent(secret);
    for (const variant of new Set([secret, encoded, encoded.replace(/%20/gu, "+")])) {
      if (variant.length >= 3) text = text.split(variant).join("[REDACTED]");
    }
  }
  return text;
}

function homeDirectories(extraHomeDirectory) {
  return [...new Set([extraHomeDirectory, process.env.HOME, homedir()].filter((value) => typeof value === "string" && value.length > 1))]
    .sort((left, right) => right.length - left.length);
}

function redactHomePaths(text, extraHomeDirectory) {
  for (const directory of homeDirectories(extraHomeDirectory)) {
    const escaped = directory.replace(/[.*+?^${}()|[\]\\]/gu, "\\$&");
    text = text.replace(new RegExp(`${escaped}(?=$|[/\\\\])`, "gu"), "~");
  }
  return text
    .replace(/(?:file:\/\/)?\/home\/[^/\s"'<>]+/gu, (path) => path.replace(/^file:\/\//u, "").replace(/^\/home\/[^/]+/u, "~"))
    .replace(/\/Users\/[^/\s"'<>]+/gu, "~")
    .replace(/\/root(?=$|[/\\\s"'<>):])/gu, "~");
}

function redactUrl(rawUrl) {
  try {
    const url = new URL(rawUrl);
    const queryKeys = [...url.searchParams.keys()];
    const query = queryKeys.length
      ? `?${queryKeys.map((key) => `${encodeURIComponent(key)}=[REDACTED]`).join("&")}`
      : "";
    const fragment = url.hash ? "#[REDACTED]" : "";
    return `${url.protocol}//${url.host}${url.pathname}${query}${fragment}`;
  } catch {
    return rawUrl.replace(/[?#].*$/u, "?[REDACTED]");
  }
}

export function redactDiagnosticText(value, { secrets = [], homeDirectory } = {}) {
  let text = String(value)
    .replace(/\u001b\[[0-9;]*m/gu, "")
    .replace(/\bBearer\s+[^\s"'<>]+/giu, "Bearer [REDACTED]")
    .replace(/\bBasic\s+[A-Za-z0-9+/=_-]{8,}/giu, "Basic [REDACTED]")
    .replace(/\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b/gu, "[REDACTED_JWT]");

  text = redactKnownSecrets(text, secrets);
  text = text.replace(URL_PATTERN, redactUrl);
  text = text.replace(SECRET_ASSIGNMENT, (match, quote, key, separator, doubleQuoted, singleQuoted, bareValue) => {
    const valueText = doubleQuoted ?? singleQuoted ?? bareValue ?? "";
    if (/^(?:authorization|proxy-authorization)$/iu.test(key)
      && /^(Bearer|Basic)$/iu.test(valueText)) {
      return `${quote}${key}${separator}${valueText} [REDACTED]`;
    }
    if (key.toLowerCase() === "code" && /^\d{3}$/u.test(valueText)) return match;
    return `${quote}${key}${separator}[REDACTED]`;
  });
  return redactHomePaths(text, homeDirectory);
}

export function formatDiagnosticError(error, options = {}) {
  const seen = new Set();
  const parts = [];
  let current = error;
  while (current && !seen.has(current) && parts.length < 4) {
    seen.add(current);
    if (current instanceof Error) parts.push(current.stack || `${current.name}: ${current.message}`);
    else parts.push(String(current));
    current = current instanceof Error ? current.cause : null;
    if (current) parts.push("Caused by:");
  }
  const formatted = redactDiagnosticText(parts.join("\n"), options);
  const maxLength = 16_000;
  return formatted.length > maxLength ? `${formatted.slice(0, maxLength)}\n[diagnostic truncated]` : formatted;
}
