export const RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR =
  '[data-media-studio-visual-mask="recent-jobs-timestamp"]';

export function prepareRecentJobsTimestampMask(statusElement) {
  const timestamps = statusElement.querySelectorAll("time");
  if (timestamps.length !== 1) {
    throw new Error(`Expected one recent-jobs observation timestamp, found ${timestamps.length}.`);
  }

  const timestamp = timestamps[0];
  const trailingPunctuation = timestamp.nextSibling;
  if (trailingPunctuation?.nodeType !== 3 || trailingPunctuation.textContent !== ".") {
    throw new Error("The recent-jobs observation timestamp must be followed by its trailing period text node.");
  }

  const rect = timestamp.getBoundingClientRect();
  if (![rect.left, rect.right, rect.top, rect.bottom, rect.width, rect.height].every(Number.isFinite)
      || rect.width <= 0 || rect.height <= 0) {
    throw new Error("The recent-jobs timestamp box must have measurable positive geometry.");
  }

  const document = statusElement.ownerDocument;
  const punctuationRange = document.createRange();
  punctuationRange.selectNode(trailingPunctuation);
  const punctuationRect = punctuationRange.getBoundingClientRect();
  if (![punctuationRect.left, punctuationRect.right, punctuationRect.top, punctuationRect.bottom,
    punctuationRect.width, punctuationRect.height].every(Number.isFinite)
      || punctuationRect.width <= 0 || punctuationRect.height <= 0) {
    throw new Error("The recent-jobs trailing period must have measurable positive geometry.");
  }

  const left = Math.min(rect.left, punctuationRect.left);
  const right = Math.max(rect.right, punctuationRect.right);
  const top = Math.min(rect.top, punctuationRect.top);
  const bottom = Math.max(rect.bottom, punctuationRect.bottom);
  const mask = document.createElement("span");
  mask.setAttribute("data-media-studio-visual-mask", "recent-jobs-timestamp");
  mask.setAttribute("aria-hidden", "true");
  mask.style.cssText = `position:fixed;left:${Math.floor(left)}px;top:${Math.floor(top)}px;`
    + `width:${Math.max(1, Math.ceil(right) - Math.floor(left))}px;`
    + `height:${Math.max(1, Math.round(bottom - top))}px;`
    + "display:block;box-sizing:border-box;margin:0;padding:0;border:0;opacity:0;pointer-events:none;";
  document.body.append(mask);

  return 1;
}

export function restoreRecentJobsTimestampMask(statusElement) {
  for (const mask of statusElement.ownerDocument.querySelectorAll(
    '[data-media-studio-visual-mask="recent-jobs-timestamp"]')) {
    mask.remove();
  }
}
