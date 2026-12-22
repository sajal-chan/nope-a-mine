import React, { useCallback, useRef, useState } from 'react';
import { useFocusEffect } from '@react-navigation/native';
import {
  AppState,
  AppStateStatus,
  Button,
  ScrollView,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import {
  blocking,
  EmergencyPhase,
  RuntimeSnapshot,
} from '../native/BlockingModule';

const phaseLabels: Record<EmergencyPhase, string> = {
  INACTIVE: 'No active blocking session',
  BLOCKING: 'Blocking',
  WAITING: 'Waiting for emergency access',
  READY_TO_UNLOCK: 'Ready to confirm',
  OVERRIDE_ACTIVE: 'Emergency access active',
};

const commands = {
  request: blocking.requestEmergencyAccess,
  confirm: blocking.confirmEmergencyAccess,
  cancel: blocking.cancelEmergencyAccess,
};

type Action = keyof typeof commands;

function duration(milliseconds: number): string {
  const totalSeconds = Math.ceil(milliseconds / 1_000);
  const hours = Math.floor(totalSeconds / 3_600);
  const minutes = String(Math.floor(totalSeconds / 60) % 60);
  const seconds = String(totalSeconds % 60).padStart(2, '0');
  return hours
    ? `${hours}:${minutes.padStart(2, '0')}:${seconds}`
    : `${minutes}:${seconds}`;
}

function message(error: unknown): string {
  return error instanceof Error ? error.message : 'Native operation failed';
}

export default function DashboardScreen({
  openHistory,
  openPermissions,
  openSchedule,
}: {
  openHistory: () => void;
  openPermissions: () => void;
  openSchedule: () => void;
}): React.JSX.Element {
  const [snapshot, setSnapshot] = useState<RuntimeSnapshot | null>(null);
  const [statusError, setStatusError] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const active = useRef(false);
  const generation = useRef(0);
  const commandInFlight = useRef(false);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  const stopRefresh = useCallback(() => {
    generation.current++;
    if (timer.current !== undefined) clearTimeout(timer.current);
  }, []);

  const refresh = useCallback(async function poll() {
    if (!active.current || commandInFlight.current) return;
    const current = ++generation.current;
    let delay = 5_000;
    try {
      const next = await blocking.getRuntimeSnapshot();
      if (current !== generation.current) return;
      setSnapshot(next);
      setStatusError(null);
      if (next.enforcement.available && next.phase !== 'INACTIVE')
        delay = 1_000;
    } catch (reason) {
      if (current !== generation.current) return;
      setSnapshot(null);
      setStatusError(message(reason));
    } finally {
      if (active.current && current === generation.current)
        timer.current = setTimeout(poll, delay);
    }
  }, []);

  const refreshNow = () => {
    stopRefresh();
    setActionError(null);
    refresh();
  };

  useFocusEffect(
    useCallback(() => {
      const update = (state: AppStateStatus | null) => {
        stopRefresh();
        active.current = !state || state === 'active';
        setSnapshot(null);
        if (!active.current) return;
        setBusy(commandInFlight.current);
        setActionError(null);
        setStatusError(null);
        refresh();
      };
      const subscription = AppState.addEventListener('change', update);
      update(AppState.currentState);
      return () => {
        active.current = false;
        stopRefresh();
        subscription.remove();
      };
    }, [refresh, stopRefresh]),
  );

  const run = async (action: Action) => {
    if (
      !active.current ||
      commandInFlight.current ||
      !snapshot?.enforcement.available ||
      !snapshot.actions[action]
    )
      return;
    stopRefresh();
    const current = generation.current;
    commandInFlight.current = true;
    setBusy(true);
    setActionError(null);
    try {
      const next = await commands[action]();
      if (current !== generation.current) return;
      setSnapshot(next);
      setStatusError(null);
    } catch (reason) {
      if (current !== generation.current) return;
      setSnapshot(null);
      setActionError(message(reason));
    } finally {
      commandInFlight.current = false;
      if (active.current) {
        setBusy(false);
        if (current === generation.current)
          timer.current = setTimeout(refresh, 1_000);
        else refresh();
      }
    }
  };

  const session = snapshot?.activeSession;
  const next = snapshot?.nextSession;
  const available = snapshot?.enforcement.available;
  const apps = session?.packages.map(
    name =>
      snapshot?.supportedApps?.find(app => app.packageName === name)?.label ??
      name,
  );
  const endTime = session?.endTime;
  const phase = snapshot?.phase;
  const remaining = snapshot?.remaining;
  const error = actionError ?? statusError;

  return (
    <SafeAreaView style={styles.page}>
      <ScrollView contentContainerStyle={styles.content}>
        <Text style={styles.title}>Morning Blocker</Text>
        <View style={styles.panel}>
          <Text style={styles.heading}>
            {snapshot && available
              ? phaseLabels[snapshot.phase]
              : snapshot || error
              ? 'Enforcement unavailable'
              : 'Checking blocking status...'}
          </Text>
          {snapshot && !available ? (
            <Text style={styles.body} accessibilityRole="alert">
              {snapshot.enforcement.reason}
            </Text>
          ) : null}
          {error ? (
            <Text style={styles.body} accessibilityRole="alert">
              {error}
            </Text>
          ) : null}
          {available && session && remaining ? (
            <>
              <Text style={styles.body}>{apps?.join(', ')}</Text>
              <Text
                style={styles.body}
              >{`Today's session: ${session.startTime}?${endTime}`}</Text>
              <Text style={styles.body}>{`Unlocks at ${endTime}`}</Text>
              <Text style={styles.body}>{`Session remaining: ${duration(
                remaining.sessionMillis,
              )}`}</Text>
              {phase === 'WAITING' ? (
                <Text style={styles.body}>{`Wait remaining: ${duration(
                  remaining.waitMillis,
                )}`}</Text>
              ) : null}
              {phase === 'OVERRIDE_ACTIVE' ? (
                <Text
                  style={styles.body}
                >{`Emergency access remaining: ${duration(
                  remaining.accessMillis,
                )}`}</Text>
              ) : null}
              {phase === 'BLOCKING' && snapshot?.used ? (
                <Text style={styles.body}>
                  Emergency access has already been used.
                </Text>
              ) : null}
              {snapshot?.actions.request ? (
                <Button
                  title="Request emergency access"
                  disabled={busy}
                  onPress={() => run('request')}
                />
              ) : null}
              {snapshot?.actions.confirm ? (
                <Button
                  title="Confirm emergency access"
                  disabled={busy}
                  onPress={() => run('confirm')}
                />
              ) : null}
              {snapshot?.actions.cancel ? (
                <Button
                  title="Cancel request"
                  disabled={busy}
                  onPress={() => run('cancel')}
                />
              ) : null}
            </>
          ) : null}
        </View>
        {snapshot ? (
          <>
            <Text style={styles.body}>
              {next
                ? `Next session: ${next.startsAt.replace('T', ' ')}?${
                    next.endsAt.split('T')[1]
                  }`
                : 'No upcoming session'}
            </Text>
            {snapshot.changesDeferred && snapshot.effectiveFrom ? (
              <Text
                style={styles.body}
              >{`Changes apply from ${snapshot.effectiveFrom}`}</Text>
            ) : null}
          </>
        ) : null}
        <Button title="Refresh status" disabled={busy} onPress={refreshNow} />
        <Button title="Accessibility access" onPress={openPermissions} />
        <Button title="Apps and schedule" onPress={openSchedule} />
        <Button title="History" onPress={openHistory} />
      </ScrollView>
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  page: { flex: 1, backgroundColor: '#faf8f3' },
  content: { padding: 24, gap: 16 },
  panel: { backgroundColor: '#e5eee7', padding: 16, gap: 8, borderRadius: 8 },
  title: { color: '#19251d', fontSize: 28, fontWeight: '700' },
  body: { color: '#334338', fontSize: 16 },
  heading: { color: '#19251d', fontSize: 20, fontWeight: '600' },
});
