/**
 * Bound a live-session request, including token and response-body reads.
 * The operation may ignore cancellation, so also race it against the abort.
 */
export async function withLiveRequestDeadline(ownerSignal, timeoutMillis, operation) {
  const controller = new AbortController();
  const abortFromOwner = () => controller.abort(ownerSignal.reason);
  if (ownerSignal.aborted) abortFromOwner();
  else ownerSignal.addEventListener("abort", abortFromOwner, { once: true });
  const timer = setTimeout(() => controller.abort(new Error("Live session request timed out.")), timeoutMillis);
  let onAbort;
  try {
    const cancelled = new Promise((_, reject) => {
      onAbort = () => reject(controller.signal.reason);
      if (controller.signal.aborted) onAbort();
      else controller.signal.addEventListener("abort", onAbort, { once: true });
    });
    const work = Promise.resolve().then(() => {
      controller.signal.throwIfAborted();
      return operation(controller.signal);
    });
    return await Promise.race([work, cancelled]);
  } finally {
    clearTimeout(timer);
    ownerSignal.removeEventListener("abort", abortFromOwner);
    if (onAbort) controller.signal.removeEventListener("abort", onAbort);
  }
}
