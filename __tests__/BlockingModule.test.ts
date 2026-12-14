import { NativeModules } from 'react-native';
import { blocking } from '../src/native/BlockingModule';

afterEach(() => {
  delete NativeModules.Blocking;
});

it('forwards configuration reads including effective and editable policy', async () => {
  const snapshot = {
    policy: null,
    activeSession: null,
    effectiveFrom: null,
    changesDeferred: false,
    supportedApps: [],
  };
  NativeModules.Blocking = {
    getScheduleConfiguration: jest.fn().mockResolvedValue(snapshot),
  };
  await expect(blocking.getScheduleConfiguration()).resolves.toEqual(snapshot);
  expect(NativeModules.Blocking.getScheduleConfiguration).toHaveBeenCalledTimes(
    1,
  );
});

it('saves the selected policy without adding JavaScript authorization timestamps', async () => {
  const policy = {
    startTime: '06:00',
    endTime: '09:00',
    weekdays: [1, 2],
    packages: ['com.instagram.android'],
  };
  const snapshot = {
    policy,
    activeSession: null,
    effectiveFrom: '2026-11-02',
    changesDeferred: false,
    supportedApps: [],
  };
  NativeModules.Blocking = {
    saveScheduleConfiguration: jest.fn().mockResolvedValue(snapshot),
  };
  await expect(blocking.saveScheduleConfiguration(policy)).resolves.toEqual(
    snapshot,
  );
  expect(NativeModules.Blocking.saveScheduleConfiguration).toHaveBeenCalledWith(
    policy,
  );
});

it('preserves configuration read and save failures', async () => {
  const error = new Error('Native storage unavailable');
  NativeModules.Blocking = {
    getScheduleConfiguration: jest.fn().mockRejectedValue(error),
    saveScheduleConfiguration: jest.fn().mockRejectedValue(error),
  };
  await expect(blocking.getScheduleConfiguration()).rejects.toBe(error);
  await expect(
    blocking.saveScheduleConfiguration({
      startTime: '06:00',
      endTime: '09:00',
      weekdays: [],
      packages: [],
    }),
  ).rejects.toBe(error);
});

it('forwards authoritative status from Kotlin', async () => {
  const status = {
    enabled: true,
    connected: true,
    blocking: false,
    error: null,
  };
  NativeModules.Blocking = { getStatus: jest.fn().mockResolvedValue(status) };
  await expect(blocking.getStatus()).resolves.toEqual(status);
  expect(NativeModules.Blocking.getStatus).toHaveBeenCalledTimes(1);
});

it('opens native settings only when requested', async () => {
  NativeModules.Blocking = {
    openAccessibilitySettings: jest.fn().mockResolvedValue(undefined),
  };
  await blocking.openAccessibilitySettings();
  expect(
    NativeModules.Blocking.openAccessibilitySettings,
  ).toHaveBeenCalledTimes(1);
});

it('reports an unavailable native bridge explicitly', async () => {
  delete NativeModules.Blocking;
  await expect(blocking.getStatus()).rejects.toThrow(
    'Android blocking module is unavailable',
  );
});

it('preserves native settings failures', async () => {
  NativeModules.Blocking = {
    openAccessibilitySettings: jest
      .fn()
      .mockRejectedValue(new Error('Settings unavailable')),
  };
  await expect(blocking.openAccessibilitySettings()).rejects.toThrow(
    'Settings unavailable',
  );
});

const morningPolicy = {
  startTime: '06:00',
  endTime: '09:00',
  weekdays: [1, 2],
  packages: ['com.instagram.android'],
};

function runtime(revision = '1') {
  return {
    revision,
    phase: 'BLOCKING',
    enforcement: { available: true, reason: null as string | null },
    policy: morningPolicy,
    activeSession: { ...morningPolicy, date: '2026-12-07' },
    effectiveFrom: '2026-12-07',
    changesDeferred: false,
    nextSession: { startsAt: '2026-12-08T06:00', endsAt: '2026-12-08T09:00' },
    remaining: { sessionMillis: 7_200_000, waitMillis: 0, accessMillis: 0 },
    used: false,
    actions: { request: true, confirm: false, cancel: false },
  };
}

it('forwards every runtime operation without JavaScript authorization arguments', async () => {
  const request = {
    ...runtime('2'),
    phase: 'WAITING',
    remaining: { ...runtime().remaining, waitMillis: 60_000 },
    actions: { request: false, confirm: false, cancel: true },
  };
  const confirm = {
    ...runtime('3'),
    phase: 'OVERRIDE_ACTIVE',
    used: true,
    remaining: { ...runtime().remaining, accessMillis: 600_000 },
    actions: { request: false, confirm: false, cancel: false },
  };
  const native = {
    getRuntimeSnapshot: jest.fn().mockResolvedValue(runtime()),
    requestEmergencyAccess: jest.fn().mockResolvedValue(request),
    confirmEmergencyAccess: jest.fn().mockResolvedValue(confirm),
    cancelEmergencyAccess: jest.fn().mockResolvedValue(runtime('4')),
  };
  NativeModules.Blocking = native;

  await expect(blocking.getRuntimeSnapshot()).resolves.toEqual(runtime());
  await expect(blocking.requestEmergencyAccess()).resolves.toEqual(request);
  await expect(blocking.confirmEmergencyAccess()).resolves.toEqual(confirm);
  await expect(blocking.cancelEmergencyAccess()).resolves.toEqual(runtime('4'));
  for (const method of Object.values(native)) {
    expect(method).toHaveBeenCalledTimes(1);
    expect(method).toHaveBeenCalledWith();
  }
});

it('preserves unavailable enforcement separately from the schedule phase', async () => {
  const snapshot = {
    ...runtime(),
    enforcement: {
      available: false,
      reason: 'Accessibility service is disconnected',
    },
    actions: { request: false, confirm: false, cancel: false },
  };
  NativeModules.Blocking = {
    getRuntimeSnapshot: jest.fn().mockResolvedValue(snapshot),
  };
  await expect(blocking.getRuntimeSnapshot()).resolves.toEqual(snapshot);
});

it('rejects unavailable command results and malformed snapshots', async () => {
  const invalid = {
    ...runtime(),
    phase: 'READY_TO_UNLOCK',
    enforcement: { available: false, reason: 'Accessibility is disabled' },
    actions: { request: false, confirm: true, cancel: true },
  };
  NativeModules.Blocking = {
    getRuntimeSnapshot: jest
      .fn()
      .mockResolvedValue({ ...runtime(), revision: '01' }),
    confirmEmergencyAccess: jest.fn().mockResolvedValue(invalid),
    cancelEmergencyAccess: jest.fn().mockResolvedValue({
      ...invalid,
      actions: { request: false, confirm: false, cancel: false },
    }),
  };
  await expect(blocking.getRuntimeSnapshot()).rejects.toThrow(
    'Invalid native runtime snapshot',
  );
  await expect(blocking.confirmEmergencyAccess()).rejects.toThrow(
    'Invalid native runtime snapshot',
  );
  await expect(blocking.cancelEmergencyAccess()).rejects.toThrow(
    'Native enforcement unavailable',
  );
});

it('preserves native invalid-transition and storage errors', async () => {
  const invalid = Object.assign(new Error('The wait has not finished'), {
    code: 'INVALID_EMERGENCY_TRANSITION',
  });
  const offline = Object.assign(new Error('Native storage failed'), {
    code: 'RUNTIME_UNAVAILABLE',
  });
  NativeModules.Blocking = {
    confirmEmergencyAccess: jest.fn().mockRejectedValue(invalid),
    getRuntimeSnapshot: jest.fn().mockRejectedValue(offline),
  };
  await expect(blocking.confirmEmergencyAccess()).rejects.toBe(invalid);
  await expect(blocking.getRuntimeSnapshot()).rejects.toBe(offline);
});

it('reports when confirmation returns without granting access', async () => {
  NativeModules.Blocking = {
    confirmEmergencyAccess: jest.fn().mockResolvedValue(runtime()),
  };
  await expect(blocking.confirmEmergencyAccess()).rejects.toThrow(
    'Native confirmation returned without an active override',
  );
});

it('rejects an active override that would outlast the morning session', async () => {
  NativeModules.Blocking = {
    confirmEmergencyAccess: jest.fn().mockResolvedValue({
      ...runtime(),
      phase: 'OVERRIDE_ACTIVE',
      used: true,
      remaining: { sessionMillis: 2_000, waitMillis: 0, accessMillis: 3_000 },
      actions: { request: false, confirm: false, cancel: false },
    }),
  };
  await expect(blocking.confirmEmergencyAccess()).rejects.toThrow(
    'Invalid native runtime snapshot',
  );
});

it('rejects a stale runtime read after a command or schedule save', async () => {
  let resolveFirst!: (snapshot: unknown) => void;
  let resolveSecond!: (snapshot: unknown) => void;
  const saved = {
    policy: morningPolicy,
    activeSession: null,
    effectiveFrom: '2026-12-07',
    changesDeferred: false,
    supportedApps: [],
    revision: '10000000000000001',
  };
  NativeModules.Blocking = {
    getRuntimeSnapshot: jest
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise(resolve => {
            resolveFirst = resolve;
          }),
      )
      .mockImplementationOnce(
        () =>
          new Promise(resolve => {
            resolveSecond = resolve;
          }),
      ),
    cancelEmergencyAccess: jest
      .fn()
      .mockResolvedValue(runtime('10000000000000000')),
    saveScheduleConfiguration: jest.fn().mockResolvedValue(saved),
  };

  const oldRead = blocking.getRuntimeSnapshot();
  await blocking.cancelEmergencyAccess();
  resolveFirst(runtime('9999999999999999'));
  await expect(oldRead).rejects.toThrow('Stale native runtime response');

  const nextRead = blocking.getRuntimeSnapshot();
  await blocking.saveScheduleConfiguration(morningPolicy);
  resolveSecond(runtime('10000000000000000'));
  await expect(nextRead).rejects.toThrow('Stale native runtime response');
});

it('reports missing runtime methods and a missing native bridge', async () => {
  NativeModules.Blocking = {};
  await expect(blocking.requestEmergencyAccess()).rejects.toThrow(
    'Native runtime method is unavailable',
  );
  delete NativeModules.Blocking;
  await expect(blocking.getRuntimeSnapshot()).rejects.toThrow(
    'Android blocking module is unavailable',
  );
});

it('rejects a response from a replaced bridge', async () => {
  let resolveOld!: (snapshot: unknown) => void;
  NativeModules.Blocking = {
    getRuntimeSnapshot: jest.fn().mockImplementation(
      () =>
        new Promise(resolve => {
          resolveOld = resolve;
        }),
    ),
  };
  const oldRead = blocking.getRuntimeSnapshot();
  NativeModules.Blocking = {
    getRuntimeSnapshot: jest.fn().mockResolvedValue(runtime()),
  };
  await blocking.getRuntimeSnapshot();
  resolveOld(runtime('2'));
  await expect(oldRead).rejects.toThrow('Stale native runtime response');
});

it('accepts existing native schedules with second-precision local times', async () => {
  const policy = { ...morningPolicy, startTime: '06:00:30' };
  const snapshot = {
    ...runtime(),
    policy,
    activeSession: { ...policy, date: '2026-12-07' },
    nextSession: {
      startsAt: '2026-12-08T06:00:30',
      endsAt: '2026-12-08T09:00',
    },
  };
  NativeModules.Blocking = {
    getRuntimeSnapshot: jest.fn().mockResolvedValue(snapshot),
  };
  await expect(blocking.getRuntimeSnapshot()).resolves.toEqual(snapshot);
});
