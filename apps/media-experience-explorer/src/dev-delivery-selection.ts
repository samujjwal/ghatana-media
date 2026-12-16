/** Exact artifact selection passed to the delivery page in a URL fragment. */
export interface DeliverySelection {
  artifactId: string;
  artifactVersionId: string;
}

const OPAQUE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const DIGEST_VERSION = /^(?:sha256:)?[0-9a-f]{64}$/u;

export function parseDeliverySelection(fragment: string): DeliverySelection | null {
  const params = new URLSearchParams(fragment.replace(/^#/u, ""));
  if ([...params.keys()].length !== 2 || params.getAll("artifactId").length !== 1
    || params.getAll("artifactVersionId").length !== 1) return null;
  const artifactId = params.get("artifactId") ?? "";
  const artifactVersionId = params.get("artifactVersionId") ?? "";
  if (!OPAQUE_ID.test(artifactId) || !OPAQUE_ID.test(artifactVersionId) || DIGEST_VERSION.test(artifactVersionId)) return null;
  return { artifactId, artifactVersionId };
}

export function deliverySelectionFragment(selection: DeliverySelection): string | null {
  const params = new URLSearchParams({ artifactId: selection.artifactId, artifactVersionId: selection.artifactVersionId });
  const fragment = `#${params.toString()}`;
  return parseDeliverySelection(fragment) ? fragment : null;
}
