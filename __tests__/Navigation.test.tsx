import React from 'react';
import { AppState, Button, Text } from 'react-native';
import { act, create, ReactTestRenderer } from 'react-test-renderer';
import App from '../App';
import { blocking } from '../src/native/BlockingModule';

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
    openAccessibilitySettings: jest.fn(),
    getScheduleConfiguration: jest.fn(),
    saveScheduleConfiguration: jest.fn(),
  },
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

beforeEach(() => {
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
