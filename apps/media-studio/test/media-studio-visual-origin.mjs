// Locator screenshots enclose the document-space rectangle in whole pixels.
// Align this static, auto-sized region to that grid so unrelated content above
// it cannot change the raster phase. Preserve the enclosing screenshot height.
export async function alignCompletedUploadCapture(region) {
  const originalStyle = await region.evaluate((element) => {
    const style = getComputedStyle(element);
    if (style.position !== "static" || style.transform !== "none") {
      throw new Error("Completed-upload capture requires a static, untransformed region.");
    }
    const original = element.getAttribute("style");
    const scale = window.devicePixelRatio;
    const documentTop = (element.getBoundingClientRect().top + window.scrollY) * scale;
    const fraction = (documentTop - Math.floor(documentTop)) / scale;
    element.style.position = "relative";
    element.style.top = `${-fraction}px`;
    element.style.paddingBottom = `${Number.parseFloat(style.paddingBottom) + 1 / scale}px`;
    return original;
  });
  return async () => {
    await region.evaluate((element, original) => {
      if (original === null) element.removeAttribute("style");
      else element.setAttribute("style", original);
    }, originalStyle);
  };
}
