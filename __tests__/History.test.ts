import { NativeModules } from 'react-native';
import { history } from '../src/native/History';

const getHistoryPage = jest.fn();
const cursor = { occurredAtEpochMillis: 100, eventId: 'attempt:1' };
const event = {
  ...cursor,
  type: 'APP_ENTRY_ATTEMPT',
  sessionId: '2026-12-22',
  observedAtEpochMillis: 101,
  packageName: 'com.instagram.android',
  appLabel: 'Instagram',
};

beforeEach(() => {
  getHistoryPage.mockReset();
  NativeModules.Blocking = { getHistoryPage };
});
afterEach(() => {
  delete NativeModules.Blocking;
});

it('forwards a typed cursor and preserves event fields', async () => {
  const page = { events: [event], next: cursor };
  getHistoryPage.mockResolvedValue(page);
  await expect(history.recent(20, cursor)).resolves.toEqual(page);
  expect(getHistoryPage).toHaveBeenCalledWith(20, cursor);
});

it('propagates native read errors and rejects invalid pages and missing bridge methods', async () => {
  getHistoryPage.mockRejectedValueOnce(new Error('Read failed'));
  await expect(history.recent(20, null)).rejects.toThrow('Read failed');
  getHistoryPage.mockResolvedValueOnce({
    events: [{ ...event, type: 'UNKNOWN' }],
    next: null,
  });
  await expect(history.recent(20, null)).rejects.toThrow(
    'Invalid native history page',
  );
  getHistoryPage.mockResolvedValueOnce({
    events: [event],
    next: { ...cursor, eventId: 'different' },
  });
  await expect(history.recent(20, null)).rejects.toThrow(
    'Invalid native history page',
  );
  delete NativeModules.Blocking;
  await expect(history.recent(20, null)).rejects.toThrow(
    'Native history is unavailable',
  );
});
