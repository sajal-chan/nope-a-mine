import React from 'react';
import { AppState, Button, Text } from 'react-native';
import { act, create, ReactTestRenderer } from 'react-test-renderer';
import App from '../App';
import { blocking, RuntimeSnapshot } from '../src/native/BlockingModule';

let mockNavigationState: { routes: { name: string }[] } | undefined;
jest.mock('@react-navigation/native', () => {
  const actual = jest.requireActual('@react-navigation/native');
  const ReactModule = require('react');
  return {
    ...actual,
    NavigationContainer: (props: object) =>
      ReactModule.createElement(actual.NavigationContainer, {
        ...props,
        onStateChange: (state: typeof mockNavigationState) => {
          mockNavigationState = state;
        },
      }),
  };
});

jest.mock('../src/native/BlockingModule', () => ({
  blocking: {
    getStatus: jest.fn(),
    getRuntimeSnapshot: jest.fn(),
    requestEmergencyAccess: jest.fn(),
    confirmEmergencyAccess: jest.fn(),
    cancelEmergencyAccess: jest.fn(),
    openAccessibilitySettings: jest.fn(),
    getScheduleConfiguration: jest.fn(),
    saveScheduleConfiguration: jest.fn(),
  },
}));

jest.mock('../src/native/History', () => ({
  history: { recent: jest.fn().mockResolvedValue({ events: [], next: null }) },
}));

let tree: ReactTestRenderer;
const press = async (title: string) => {
  await act(async () =>
    tree.root
      .findAllByType(Button)
      .find(node => node.props.title === title)!
      .props.onPress(),
  );
};
const text = () =>
  tree.root
    .findAllByType(Text)
    .map(node => React.Children.toArray(node.props.children).join(''))
    .join(' ');

const originalState = AppState.currentState;

beforeEach(() => {
  jest.clearAllMocks();
  AppState.currentState = 'active';
  jest.mocked(blocking.getRuntimeSnapshot).mockResolvedValue(runtime());
  jest.mocked(blocking.getStatus).mockResolvedValue({
    enabled: false,
    connected: false,
    blocking: false,
    error: null,
  });
  jest.mocked(blocking.getScheduleConfiguration).mockResolvedValue({
    policy: null,
    activeSession: null,
    effectiveFrom: null,
    changesDeferred: false,
    supportedApps: [],
  });
});
afterEach(async () => {
  if (tree) await act(async () => tree.unmount());
  AppState.currentState = originalState;
  jest.useRealTimers();
});

it('lets a person reach the dashboard and schedule without silently saving defaults', async () => {
  await act(async () => {
    tree = create(<App />);
  });
  expect(text()).toContain('foreground app');
  expect(blocking.openAccessibilitySettings).not.toHaveBeenCalled();
  await press('Continue to dashboard');
  await press('Apps and schedule');
  expect(text()).toContain('No schedule saved');
  expect(blocking.saveScheduleConfiguration).not.toHaveBeenCalled();
});

it('opens the dashboard for a returning saved configuration', async () => {
  jest.mocked(blocking.getScheduleConfiguration).mockResolvedValue({
    policy: {
      startTime: '06:00',
      endTime: '09:00',
      weekdays: [1],
      packages: ['com.instagram.android'],
    },
    activeSession: null,
    effectiveFrom: null,
    changesDeferred: false,
    supportedApps: [],
  });
  await act(async () => {
    tree = create(<App />);
  });
  expect(
    tree.root
      .findAllByType(Button)
      .some(node => node.props.title === 'Apps and schedule'),
  ).toBe(true);
  expect(
    tree.root
      .findAllByType(Button)
      .some(node => node.props.title === 'Accessibility access'),
  ).toBe(true);
});

it('opens local history from the dashboard', async () => {
  await act(async () => {
    tree = create(<App />);
  });
  await press('Continue to dashboard');
  await press('History');
  expect(text()).toContain('No history recorded yet');
  expect(mockNavigationState?.routes.slice(-1)[0]?.name).toBe('History');
});

it('keeps an unfinished draft when navigating back until discard is confirmed', async () => {
  const alert = jest
    .spyOn(require('react-native').Alert, 'alert')
    .mockImplementation(() => {});
  await act(async () => {
    tree = create(<App />);
  });
  await press('Continue to dashboard');
  await press('Apps and schedule');
  const input = tree.root
    .findAllByType(require('react-native').TextInput)
    .find(node => node.props.accessibilityLabel === 'Start time')!;
  await act(async () => input.props.onChangeText('07:00'));
  await press('Back to dashboard');
  expect(alert).toHaveBeenCalledWith(
    'Discard unsaved changes?',
    expect.any(String),
    expect.any(Array),
  );
  expect(input.props.value).toBe('07:00');
  expect(blocking.saveScheduleConfiguration).not.toHaveBeenCalled();
  alert.mockRestore();
});

it('returns to the existing dashboard across repeated permission visits', async () => {
  await act(async () => {
    tree = create(<App />);
  });
  await press('Continue to dashboard');
  for (let i = 0; i < 2; i++) {
    await press('Accessibility access');
    await press('Continue to dashboard');
  }
  expect(mockNavigationState?.routes.map(route => route.name)).toEqual([
    'Dashboard',
  ]);
});

it('shows the native emergency countdown until the grant ends', async () => {
  jest.useFakeTimers();
  const originalAppState = AppState.currentState;
  AppState.currentState = 'active';
  try {
    const policy = {
      startTime: '06:00',
      endTime: '09:00',
      weekdays: [1],
      packages: ['com.instagram.android'],
    };
    const activeSnapshot = {
      revision: '1',
      phase: 'OVERRIDE_ACTIVE' as const,
      enforcement: { available: true, reason: null },
      policy,
      activeSession: { ...policy, date: '2026-12-14' },
      effectiveFrom: null,
      changesDeferred: false,
      nextSession: null,
      used: true,
      actions: { request: false, confirm: false, cancel: false },
      remaining: {
        sessionMillis: 900_000,
        waitMillis: 0,
        accessMillis: 600_000,
      },
    };
    jest
      .mocked(blocking.getRuntimeSnapshot)
      .mockResolvedValueOnce(activeSnapshot)
      .mockResolvedValueOnce({
        ...activeSnapshot,
        revision: '2',
        remaining: { ...activeSnapshot.remaining, accessMillis: 599_000 },
      })
      .mockResolvedValue({
        ...activeSnapshot,
        revision: '3',
        phase: 'BLOCKING',
        remaining: { ...activeSnapshot.remaining, accessMillis: 0 },
      });
    await act(async () => {
      tree = create(<App />);
    });
    await press('Continue to dashboard');
    expect(text()).toContain('Emergency access remaining: 10:00');
    await act(async () => jest.advanceTimersByTime(1_000));
    expect(text()).toContain('Emergency access remaining: 9:59');
    await act(async () => jest.advanceTimersByTime(1_000));
    expect(text()).not.toContain('Emergency access remaining');
  } finally {
    AppState.currentState = originalAppState;
    jest.useRealTimers();
  }
});

const frozenPolicy = {
  startTime: '06:00',
  endTime: '09:00',
  weekdays: [1],
  packages: ['com.instagram.android'],
};

function runtime(overrides: Partial<RuntimeSnapshot> = {}): RuntimeSnapshot {
  return {
    revision: '1',
    phase: 'INACTIVE',
    enforcement: { available: true, reason: null },
    policy: null,
    activeSession: null,
    effectiveFrom: null,
    changesDeferred: false,
    nextSession: null,
    used: false,
    actions: { request: false, confirm: false, cancel: false },
    remaining: { sessionMillis: 0, waitMillis: 0, accessMillis: 0 },
    ...overrides,
  };
}

function active(overrides: Partial<RuntimeSnapshot> = {}): RuntimeSnapshot {
  return runtime({
    phase: 'BLOCKING',
    policy: frozenPolicy,
    activeSession: { ...frozenPolicy, date: '2026-12-14' },
    remaining: { sessionMillis: 3_600_000, waitMillis: 0, accessMillis: 0 },
    actions: { request: true, confirm: false, cancel: false },
    ...overrides,
  });
}

async function openDashboard(snapshot?: RuntimeSnapshot) {
  if (snapshot)
    jest.mocked(blocking.getRuntimeSnapshot).mockResolvedValue(snapshot);
  await act(async () => {
    tree = create(<App />);
  });
  await press('Continue to dashboard');
}

function hasButton(title: string) {
  return tree.root
    .findAllByType(Button)
    .some(node => node.props.title === title);
}

it('shows the frozen session, native remaining time, next session and deferred date', async () => {
  await openDashboard({
    ...active({
      policy: { ...frozenPolicy, packages: ['com.reddit.frontpage'] },
      effectiveFrom: '2026-12-15',
      changesDeferred: true,
      nextSession: { startsAt: '2026-12-21T06:00', endsAt: '2026-12-21T09:00' },
    }),
    supportedApps: [
      { packageName: 'com.instagram.android', label: 'Instagram' },
    ],
  });
  expect(text()).toContain('Blocking');
  expect(text()).toContain('Instagram');
  expect(text()).toContain('Unlocks at 09:00');
  expect(text()).toContain('Session remaining: 1:00:00');
  expect(text()).toContain('Next session: 2026-12-21 06:00?09:00');
  expect(text()).toContain('Changes apply from 2026-12-15');
  expect(hasButton('Request emergency access')).toBe(true);
});

it('distinguishes inactivity, a used allowance and unavailable enforcement', async () => {
  jest.useFakeTimers();
  const snapshots = jest.mocked(blocking.getRuntimeSnapshot);
  snapshots
    .mockResolvedValueOnce(runtime())
    .mockResolvedValueOnce(
      active({
        used: true,
        actions: { request: false, confirm: false, cancel: false },
      }),
    )
    .mockResolvedValue(
      active({
        enforcement: {
          available: false,
          reason: 'Accessibility service disconnected',
        },
        actions: { request: false, confirm: false, cancel: false },
      }),
    );
  await openDashboard();
  expect(text()).toContain('No active blocking session');
  await act(async () => jest.advanceTimersByTime(5_000));
  expect(text()).toContain('Emergency access has already been used');
  await act(async () => jest.advanceTimersByTime(1_000));
  expect(text()).toContain('Enforcement unavailable');
  expect(text()).toContain('Accessibility service disconnected');
  expect(text()).not.toContain('Unlocks at');
  expect(hasButton('Request emergency access')).toBe(false);
});

it('requests once, waits for native readiness, and confirms only after a tap', async () => {
  jest.useFakeTimers();
  await openDashboard(active());
  const request = jest.mocked(blocking.requestEmergencyAccess);
  let resolve: (state: RuntimeSnapshot) => void = () => {};
  request.mockImplementationOnce(
    () =>
      new Promise(done => {
        resolve = done;
      }),
  );
  const button = tree.root
    .findAllByType(Button)
    .find(node => node.props.title === 'Request emergency access')!;
  await act(async () => {
    button.props.onPress();
    button.props.onPress();
  });
  expect(request).toHaveBeenCalledTimes(1);
  const waiting = active({
    phase: 'WAITING',
    actions: { request: false, confirm: false, cancel: true },
    remaining: {
      sessionMillis: 3_600_000,
      waitMillis: 60_000,
      accessMillis: 0,
    },
  });
  await act(async () => resolve(waiting));
  expect(text()).toContain('Wait remaining: 1:00');
  expect(hasButton('Confirm emergency access')).toBe(false);
  expect(hasButton('Cancel request')).toBe(true);
  const ready = active({
    phase: 'READY_TO_UNLOCK',
    actions: { request: false, confirm: true, cancel: true },
  });
  jest.mocked(blocking.getRuntimeSnapshot).mockResolvedValue(ready);
  await act(async () => jest.advanceTimersByTime(1_000));
  expect(text()).toContain('Ready to confirm');
  expect(blocking.confirmEmergencyAccess).not.toHaveBeenCalled();
  jest.mocked(blocking.confirmEmergencyAccess).mockResolvedValue(
    active({
      phase: 'OVERRIDE_ACTIVE',
      used: true,
      actions: { request: false, confirm: false, cancel: false },
      remaining: {
        sessionMillis: 3_600_000,
        waitMillis: 0,
        accessMillis: 600_000,
      },
    }),
  );
  await press('Confirm emergency access');
  expect(blocking.confirmEmergencyAccess).toHaveBeenCalledTimes(1);
  expect(text()).toContain('Emergency access remaining: 10:00');
});

it('forwards cancellation and hides stale controls when a native command fails', async () => {
  const waiting = active({
    phase: 'WAITING',
    actions: { request: false, confirm: false, cancel: true },
    remaining: { sessionMillis: 3_600_000, waitMillis: 1_000, accessMillis: 0 },
  });
  await openDashboard(waiting);
  jest
    .mocked(blocking.cancelEmergencyAccess)
    .mockRejectedValueOnce(new Error('Native storage unavailable'));
  await press('Cancel request');
  expect(blocking.cancelEmergencyAccess).toHaveBeenCalledTimes(1);
  expect(text()).toContain('Native storage unavailable');
  expect(hasButton('Cancel request')).toBe(false);
  jest.mocked(blocking.getRuntimeSnapshot).mockResolvedValue(waiting);
  await press('Refresh status');
  jest.mocked(blocking.cancelEmergencyAccess).mockResolvedValueOnce(active());
  await press('Cancel request');
  expect(text()).not.toContain('Native storage unavailable');
  expect(hasButton('Request emergency access')).toBe(true);
});

it('pauses background polling and ignores a read completed after resume', async () => {
  jest.useFakeTimers();
  let resolve: (state: RuntimeSnapshot) => void = () => {};
  const snapshots = jest.mocked(blocking.getRuntimeSnapshot);
  snapshots.mockImplementationOnce(
    () =>
      new Promise(done => {
        resolve = done;
      }),
  );
  await openDashboard();
  const listener = jest
    .mocked(AppState.addEventListener)
    .mock.calls.slice(-1)[0][1];
  await act(async () => listener('background'));
  await act(async () => jest.advanceTimersByTime(15_000));
  expect(snapshots).toHaveBeenCalledTimes(1);
  snapshots.mockResolvedValue(runtime());
  await act(async () => listener('active'));
  await act(async () => resolve(active()));
  expect(text()).toContain('No active blocking session');
  expect(hasButton('Request emergency access')).toBe(false);
  await act(async () => listener('background'));
  await act(async () => jest.advanceTimersByTime(15_000));
  expect(snapshots).toHaveBeenCalledTimes(2);
});

it('offers a retry when the native snapshot is unavailable', async () => {
  jest
    .mocked(blocking.getRuntimeSnapshot)
    .mockRejectedValueOnce(new Error('Policy storage unavailable'));
  await openDashboard();
  expect(text()).toContain('Policy storage unavailable');
  expect(hasButton('Apps and schedule')).toBe(true);
  await press('Refresh status');
  expect(text()).toContain('No active blocking session');
});
