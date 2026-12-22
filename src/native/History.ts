import { NativeModules } from 'react-native';

const eventTypes = [
  'SESSION_STARTED',
  'SESSION_COMPLETED',
  'APP_ENTRY_ATTEMPT',
  'EMERGENCY_REQUESTED',
  'EMERGENCY_COMPLETED',
  'EMERGENCY_CANCELLED',
  'PERMISSION_INTERRUPTED',
  'PERMISSION_DISABLED',
  'PERMISSION_RECOVERED',
] as const;

export type HistoryCursor = {
  occurredAtEpochMillis: number;
  eventId: string;
};

export type HistoryEvent = HistoryCursor & {
  type: (typeof eventTypes)[number];
  sessionId: string | null;
  observedAtEpochMillis: number;
  packageName: string | null;
  appLabel: string | null;
};

export type HistoryPage = {
  events: HistoryEvent[];
  next: HistoryCursor | null;
};

type NativeHistory = {
  getHistoryPage(limit: number, before: HistoryCursor | null): Promise<unknown>;
};

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function isDate(value: unknown): value is number {
  return (
    typeof value === 'number' &&
    Number.isSafeInteger(value) &&
    Math.abs(value) <= 8_640_000_000_000_000
  );
}

function isCursor(value: unknown): value is HistoryCursor {
  return (
    isRecord(value) &&
    typeof value.eventId === 'string' &&
    value.eventId.trim().length > 0 &&
    isDate(value.occurredAtEpochMillis)
  );
}

function isNullableText(value: unknown): value is string | null {
  return value === null || typeof value === 'string';
}

function isEvent(value: unknown): value is HistoryEvent {
  if (!isRecord(value)) return false;
  const { type, observedAtEpochMillis, sessionId, packageName, appLabel } =
    value;
  return (
    isCursor(value) &&
    eventTypes.some(eventType => eventType === type) &&
    isDate(observedAtEpochMillis) &&
    isNullableText(sessionId) &&
    isNullableText(packageName) &&
    isNullableText(appLabel)
  );
}

function isHistoryPage(value: unknown, limit: number): value is HistoryPage {
  if (
    !isRecord(value) ||
    !Array.isArray(value.events) ||
    value.events.length > limit ||
    !value.events.every(isEvent)
  )
    return false;
  const { events, next } = value;
  if (next === null) return true;
  const last = events[events.length - 1];
  return (
    isCursor(next) &&
    !!last &&
    next.eventId === last.eventId &&
    next.occurredAtEpochMillis === last.occurredAtEpochMillis
  );
}

export const history = {
  async recent(
    limit: number,
    before: HistoryCursor | null,
  ): Promise<HistoryPage> {
    const module = NativeModules.Blocking as NativeHistory | undefined;
    if (typeof module?.getHistoryPage !== 'function')
      throw new Error('Native history is unavailable');
    const page = await module.getHistoryPage(limit, before);
    if (!isHistoryPage(page, limit))
      throw new Error('Invalid native history page');
    return page;
  },
};
