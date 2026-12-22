import React from 'react';
import { Button, Text } from 'react-native';
import { act, create, ReactTestRenderer } from 'react-test-renderer';
import HistoryScreen from '../src/screens/HistoryScreen';
import { history, HistoryEvent, HistoryPage } from '../src/native/History';

jest.mock('../src/native/History', () => ({ history: { recent: jest.fn() } }));

const recent = jest.mocked(history.recent);
const time = Date.parse('2026-12-22T08:00:00Z');
const completed: HistoryEvent = {
  eventId: 'finished',
  type: 'SESSION_COMPLETED',
  sessionId: '2026-12-22',
  occurredAtEpochMillis: time,
  observedAtEpochMillis: time + 3_600_000,
  packageName: null,
  appLabel: null,
};
const blocked: HistoryEvent = {
  ...completed,
  eventId: 'entry',
  type: 'APP_ENTRY_ATTEMPT',
  occurredAtEpochMillis: time - 60_000,
  observedAtEpochMillis: time - 60_000,
  packageName: 'com.instagram.android',
  appLabel: 'Instagram',
};
const next = { eventId: completed.eventId, occurredAtEpochMillis: time };

let tree: ReactTestRenderer | undefined;
async function mount() {
  await act(async () => {
    tree = create(<HistoryScreen />);
  });
}
function text() {
  return tree!.root
    .findAllByType(Text)
    .map(node => React.Children.toArray(node.props.children).join(''))
    .join(' ');
}
function button(title: string) {
  return tree!.root
    .findAllByType(Button)
    .find(node => node.props.title === title)!;
}
async function press(title: string) {
  await act(async () => {
    button(title).props.onPress();
  });
}
function deferredPage() {
  let resolve!: (page: HistoryPage) => void;
  const promise = new Promise<HistoryPage>(done => {
    resolve = done;
  });
  return { promise, resolve };
}

beforeEach(() => recent.mockReset());
afterEach(async () => {
  if (tree) await act(async () => tree?.unmount());
  tree = undefined;
});

it('loads, retries a failed first read, and shows a real empty result', async () => {
  const pending = deferredPage();
  recent.mockReturnValueOnce(pending.promise);
  await mount();
  expect(text()).toContain('Loading history');
  await act(async () => {
    pending.resolve({ events: [], next: null });
  });
  expect(text()).toContain('No history recorded yet');
  expect(text()).not.toContain('End of history');
  recent
    .mockRejectedValueOnce(new Error('disk'))
    .mockResolvedValueOnce({ events: [], next: null });
  await press('Refresh history');
  expect(text()).toContain('Could not load history');
  await press('Retry');
  expect(text()).toContain('No history recorded yet');
});

it('keeps existing rows on paging failure and retries the same cursor once', async () => {
  recent
    .mockResolvedValueOnce({ events: [completed], next })
    .mockRejectedValueOnce(new Error('disk'))
    .mockResolvedValueOnce({ events: [blocked], next: null });
  await mount();
  expect(text()).toContain('Session completed');
  expect(text()).toContain('Recorded later');
  expect(text()).toContain('Session 2026-12-22');
  await press('Load earlier events');
  expect(text()).toContain('Could not load earlier events');
  expect(text()).toContain('Session completed');
  await act(async () => {
    const retry = button('Retry').props.onPress;
    retry();
    retry();
  });
  expect(recent.mock.calls).toEqual([
    [20, null],
    [20, next],
    [20, next],
  ]);
  expect(text()).toMatch(
    /Session completed.*Instagram entry during blocking.*End of history/,
  );
  expect(button('Load earlier events')).toBeUndefined();
});

it('ignores a paging result superseded by refresh and a result after unmount', async () => {
  const earlier = deferredPage();
  const later = deferredPage();
  const disabled: HistoryEvent = {
    ...completed,
    eventId: 'disabled',
    type: 'PERMISSION_DISABLED',
    sessionId: null,
    observedAtEpochMillis: time,
  };
  recent
    .mockResolvedValueOnce({ events: [completed], next })
    .mockReturnValueOnce(earlier.promise)
    .mockResolvedValueOnce({ events: [disabled], next: null })
    .mockReturnValueOnce(later.promise);
  await mount();
  await press('Load earlier events');
  await press('Refresh history');
  await act(async () => {
    earlier.resolve({ events: [blocked], next: null });
  });
  expect(text()).toContain('Accessibility service observed disabled');
  expect(text()).toContain('Exact change time unknown');
  expect(text()).not.toContain('Instagram entry during blocking');
  await press('Refresh history');
  await act(async () => tree?.unmount());
  tree = undefined;
  await act(async () => {
    later.resolve({ events: [blocked], next: null });
  });
  expect(recent).toHaveBeenCalledTimes(4);
});

it('uses distinct labels for requests, cancellations, grants and accessibility observations', async () => {
  const types = [
    'SESSION_STARTED',
    'EMERGENCY_REQUESTED',
    'EMERGENCY_CANCELLED',
    'EMERGENCY_COMPLETED',
    'PERMISSION_INTERRUPTED',
    'PERMISSION_RECOVERED',
  ] as const;
  recent.mockResolvedValueOnce({
    events: types.map((type, index) => ({
      ...completed,
      type,
      eventId: type,
      sessionId: type.startsWith('PERMISSION_') ? null : completed.sessionId,
      occurredAtEpochMillis: time - index,
      observedAtEpochMillis: time - index,
    })),
    next: null,
  });
  await mount();
  for (const label of [
    'Session started',
    'Emergency access requested',
    'Emergency request cancelled',
    'Emergency access granted',
    'Accessibility service observed disconnected',
    'Accessibility connection observed restored',
  ])
    expect(text()).toContain(label);
});
