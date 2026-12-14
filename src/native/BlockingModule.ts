import { NativeModules } from 'react-native';

export type BlockingStatus = {
  enabled: boolean;
  connected: boolean;
  blocking: boolean;
  error: string | null;
};

export type SchedulePolicy = {
  startTime: string;
  endTime: string;
  weekdays: number[];
  packages: string[];
};

export type ScheduleSnapshot = {
  revision?: string;
  policy: SchedulePolicy | null;
  activeSession: (SchedulePolicy & { date: string }) | null;
  effectiveFrom: string | null;
  changesDeferred: boolean;
  supportedApps: { packageName: string; label: string }[];
};

const emergencyPhases = [
  'INACTIVE',
  'BLOCKING',
  'WAITING',
  'READY_TO_UNLOCK',
  'OVERRIDE_ACTIVE',
] as const;

export type EmergencyPhase = (typeof emergencyPhases)[number];

export type RuntimeSnapshot = Omit<
  ScheduleSnapshot,
  'revision' | 'supportedApps'
> & {
  revision: string;
  supportedApps?: ScheduleSnapshot['supportedApps'];
  phase: EmergencyPhase;
  enforcement: { available: boolean; reason: string | null };
  nextSession: { startsAt: string; endsAt: string } | null;
  remaining: {
    sessionMillis: number;
    waitMillis: number;
    accessMillis: number;
  };
  used: boolean;
  actions: { request: boolean; confirm: boolean; cancel: boolean };
};

type RuntimeMethod =
  | 'getRuntimeSnapshot'
  | 'requestEmergencyAccess'
  | 'confirmEmergencyAccess'
  | 'cancelEmergencyAccess';

type NativeBlocking = {
  getScheduleConfiguration(): Promise<ScheduleSnapshot>;
  saveScheduleConfiguration(policy: SchedulePolicy): Promise<ScheduleSnapshot>;
  getStatus(): Promise<BlockingStatus>;
  openAccessibilitySettings(): Promise<void>;
} & Partial<Record<RuntimeMethod, () => Promise<unknown>>>;

const latestRevision = new WeakMap<NativeBlocking, string>();

export const blocking = {
  async getScheduleConfiguration(): Promise<ScheduleSnapshot> {
    return nativeModule().getScheduleConfiguration();
  },
  async saveScheduleConfiguration(
    policy: SchedulePolicy,
  ): Promise<ScheduleSnapshot> {
    const module = nativeModule();
    const saved = await module.saveScheduleConfiguration(policy);
    if (saved.revision !== undefined) {
      if (!isRevision(saved.revision)) {
        throw new Error('Invalid native schedule revision');
      }
      acceptRevision(module, saved.revision);
    }
    return saved;
  },
  async getRuntimeSnapshot(): Promise<RuntimeSnapshot> {
    return runtimeOperation('getRuntimeSnapshot');
  },
  async requestEmergencyAccess(): Promise<RuntimeSnapshot> {
    return runtimeOperation('requestEmergencyAccess');
  },
  async confirmEmergencyAccess(): Promise<RuntimeSnapshot> {
    return runtimeOperation('confirmEmergencyAccess');
  },
  async cancelEmergencyAccess(): Promise<RuntimeSnapshot> {
    return runtimeOperation('cancelEmergencyAccess');
  },
  async getStatus(): Promise<BlockingStatus> {
    return nativeModule().getStatus();
  },
  async openAccessibilitySettings(): Promise<void> {
    return nativeModule().openAccessibilitySettings();
  },
};

function nativeModule(): NativeBlocking {
  const module = NativeModules.Blocking;
  if (!module) {
    throw new Error('Android blocking module is unavailable');
  }
  return module;
}

async function runtimeOperation(
  method: RuntimeMethod,
): Promise<RuntimeSnapshot> {
  const module = nativeModule();
  const call = module[method];
  if (typeof call !== 'function') {
    throw new Error(`Native runtime method is unavailable (${method})`);
  }
  const snapshot = await call.call(module);
  if (!isRuntimeSnapshot(snapshot)) {
    throw new Error('Invalid native runtime snapshot');
  }
  acceptRevision(module, snapshot.revision);
  if (method !== 'getRuntimeSnapshot' && !snapshot.enforcement.available) {
    throw new Error('Native enforcement unavailable');
  }
  if (
    method === 'confirmEmergencyAccess' &&
    snapshot.phase !== 'OVERRIDE_ACTIVE'
  ) {
    throw new Error('Native confirmation returned without an active override');
  }
  return snapshot;
}

function isRevision(value: unknown): value is string {
  return typeof value === 'string' && /^(0|[1-9][0-9]*)$/.test(value);
}

function acceptRevision(module: NativeBlocking, revision: string): void {
  const latest = latestRevision.get(module);
  // The native sequence can outgrow JavaScript's safe integer range.
  if (
    module !== NativeModules.Blocking ||
    (latest !== undefined &&
      (revision.length < latest.length ||
        (revision.length === latest.length && revision <= latest)))
  ) {
    throw new Error('Stale native runtime response');
  }
  latestRevision.set(module, revision);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isTime(value: unknown): value is string {
  return (
    typeof value === 'string' &&
    /^(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d{1,9})?)?$/.test(value)
  );
}

function isDate(value: unknown): value is string {
  return (
    typeof value === 'string' &&
    /^\d{4}-\d{2}-\d{2}$/.test(value) &&
    !Number.isNaN(Date.parse(`${value}T00:00:00Z`)) &&
    new Date(`${value}T00:00:00Z`).toISOString().startsWith(value)
  );
}

function isLocalTime(value: unknown): value is string {
  if (typeof value !== 'string') {
    return false;
  }
  const [date, time, extra] = value.split('T');
  return extra === undefined && isDate(date) && isTime(time);
}

function isPolicy(value: unknown): value is SchedulePolicy {
  return (
    isRecord(value) &&
    isTime(value.startTime) &&
    isTime(value.endTime) &&
    value.startTime < value.endTime &&
    Array.isArray(value.weekdays) &&
    value.weekdays.every(
      day => Number.isInteger(day) && day >= 1 && day <= 7,
    ) &&
    Array.isArray(value.packages) &&
    value.packages.every(
      name => typeof name === 'string' && name.trim().length > 0,
    )
  );
}

function isMillis(value: unknown, maximum: number): value is number {
  return (
    typeof value === 'number' &&
    Number.isInteger(value) &&
    value >= 0 &&
    value <= maximum
  );
}

function isRuntimeSnapshot(value: unknown): value is RuntimeSnapshot {
  if (
    !isRecord(value) ||
    !isRevision(value.revision) ||
    !emergencyPhases.some(phase => phase === value.phase) ||
    (value.supportedApps !== undefined &&
      (!Array.isArray(value.supportedApps) ||
        !value.supportedApps.every(
          app =>
            isRecord(app) &&
            typeof app.packageName === 'string' &&
            typeof app.label === 'string',
        ))) ||
    (value.policy !== null && !isPolicy(value.policy)) ||
    (value.activeSession !== null &&
      (!isRecord(value.activeSession) ||
        !isDate(value.activeSession.date) ||
        !isPolicy(value.activeSession))) ||
    (value.effectiveFrom !== null && !isDate(value.effectiveFrom)) ||
    typeof value.changesDeferred !== 'boolean' ||
    typeof value.used !== 'boolean'
  ) {
    return false;
  }
  const { enforcement, nextSession, remaining, actions, phase, used } = value;
  if (
    !isRecord(enforcement) ||
    typeof enforcement.available !== 'boolean' ||
    (enforcement.available
      ? enforcement.reason !== null
      : typeof enforcement.reason !== 'string' ||
        enforcement.reason.trim() === '') ||
    (nextSession !== null &&
      (!isRecord(nextSession) ||
        !isLocalTime(nextSession.startsAt) ||
        !isLocalTime(nextSession.endsAt) ||
        nextSession.startsAt >= nextSession.endsAt)) ||
    !isRecord(remaining) ||
    !isMillis(remaining.sessionMillis, 86_400_000) ||
    !isMillis(remaining.waitMillis, 60_000) ||
    !isMillis(remaining.accessMillis, 600_000) ||
    !isRecord(actions) ||
    typeof actions.request !== 'boolean' ||
    typeof actions.confirm !== 'boolean' ||
    typeof actions.cancel !== 'boolean'
  ) {
    return false;
  }
  if (phase !== 'INACTIVE' && value.activeSession === null) {
    return false;
  }
  if (
    phase === 'OVERRIDE_ACTIVE'
      ? !used ||
        remaining.accessMillis === 0 ||
        remaining.accessMillis > remaining.sessionMillis
      : remaining.accessMillis !== 0
  ) {
    return false;
  }
  if (phase !== 'WAITING' && remaining.waitMillis !== 0) {
    return false;
  }
  const canAct = enforcement.available && value.activeSession !== null;
  return (
    (!actions.request || (canAct && phase === 'BLOCKING' && !used)) &&
    (!actions.confirm || (canAct && phase === 'READY_TO_UNLOCK' && !used)) &&
    (!actions.cancel ||
      (canAct && (phase === 'WAITING' || phase === 'READY_TO_UNLOCK')))
  );
}
