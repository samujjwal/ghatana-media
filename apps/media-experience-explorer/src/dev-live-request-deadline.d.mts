export function withLiveRequestDeadline<T>(
  ownerSignal: AbortSignal,
  timeoutMillis: number,
  operation: (signal: AbortSignal) => Promise<T>,
): Promise<T>;
