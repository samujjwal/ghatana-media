import { realpath, stat, writeFile } from "node:fs/promises";
import { isAbsolute, resolve } from "node:path";

// Capture geometry only. Source names, form values, tokens and DOM text stay out of the report.
export async function saveCompletedUploadFailure(directory, image, region, masks) {
  if (!isAbsolute(directory)) throw new Error("The diagnostic directory must be absolute.");
  const target = resolve(directory);
  const info = await stat(target);
  if (await realpath(target) !== target || !info.isDirectory() || (info.mode & 0o077) !== 0
    || (typeof process.getuid === "function" && info.uid !== process.getuid())) {
    throw new Error("The diagnostic directory must be a private, owned, non-symlink directory.");
  }
  // Preserve the exact captured image even if a later DOM measurement fails.
  await writeFile(resolve(target, "completed-upload.actual.png"), image, { flag: "wx", mode: 0o600 });
  const layout = await region.evaluate((root) => {
    const rect = (r) => ({ x: r.x, y: r.y, width: r.width, height: r.height });
    const describe = (element) => {
      const style = getComputedStyle(element);
      const textRects = [];
      for (const child of element.childNodes) {
        if (child.nodeType !== Node.TEXT_NODE || !child.textContent?.trim()) continue;
        const range = document.createRange();
        range.selectNodeContents(child);
        textRects.push(...Array.from(range.getClientRects(), rect));
      }
      return {
        tag: element.tagName.toLowerCase(), rect: rect(element.getBoundingClientRect()), textRects,
        style: Object.fromEntries(["display", "position", "boxSizing", "fontFamily", "fontSize", "fontWeight",
          "lineHeight", "whiteSpace", "overflowWrap", "padding", "margin", "borderWidth", "transform"]
          .map((key) => [key, style[key]])),
      };
    };
    const ancestors = [];
    for (let parent = root.parentElement; parent && ancestors.length < 12; parent = parent.parentElement) {
      ancestors.push({ tag: parent.tagName.toLowerCase(), rect: rect(parent.getBoundingClientRect()) });
    }
    return {
      viewport: { width: innerWidth, height: innerHeight, devicePixelRatio, scrollX, scrollY },
      region: describe(root), ancestors,
      descendants: Array.from(root.querySelectorAll("header, h2, h3, h4, p, code, label, input, button, progress, section, dl, dt, dd"))
        .slice(0, 160).map(describe),
    };
  });
  // Screenshot masks allow zero matches. evaluateAll does not wait for an
  // absent recovery control after a successful upload has removed it.
  layout.masks = await Promise.all(masks.map((mask) => mask.evaluateAll((elements) =>
    elements.map((element) => {
      const r = element.getBoundingClientRect();
      return { x: r.x, y: r.y, width: r.width, height: r.height };
    }))));
  layout.image = { width: image.readUInt32BE(16), height: image.readUInt32BE(20) };
  await writeFile(resolve(target, "completed-upload.layout.json"), JSON.stringify(layout, null, 2) + "\n",
    { flag: "wx", mode: 0o600 });
}
