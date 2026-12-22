import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Button, FlatList, StyleSheet, Text, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import {
  history,
  HistoryCursor,
  HistoryEvent,
  HistoryPage,
} from '../native/History';

const PAGE_SIZE = 20;
const labels: Record<HistoryEvent['type'], string> = {
  SESSION_STARTED: 'Session started',
  SESSION_COMPLETED: 'Session completed',
  APP_ENTRY_ATTEMPT: 'App entry during blocking',
  EMERGENCY_REQUESTED: 'Emergency access requested',
  EMERGENCY_COMPLETED: 'Emergency access granted',
  EMERGENCY_CANCELLED: 'Emergency request cancelled',
  PERMISSION_INTERRUPTED: 'Accessibility service observed disconnected',
  PERMISSION_DISABLED: 'Accessibility service observed disabled',
  PERMISSION_RECOVERED: 'Accessibility connection observed restored',
};

function EventRow({ event }: { event: HistoryEvent }): React.JSX.Element {
  const app = event.appLabel ?? event.packageName;
  const permission = event.type.startsWith('PERMISSION_');
  const ended = event.type === 'SESSION_COMPLETED';
  const later = event.observedAtEpochMillis > event.occurredAtEpochMillis;
  const time = new Date(event.occurredAtEpochMillis).toLocaleString();
  return (
    <View style={styles.row}>
      <Text style={styles.event}>
        {event.type === 'APP_ENTRY_ATTEMPT' && app
          ? app + ' entry during blocking'
          : labels[event.type]}
      </Text>
      <Text style={styles.body}>
        {permission ? 'Observed ' : ended ? 'Scheduled end ' : ''}
        {time}
      </Text>
      {event.sessionId ? (
        <Text style={styles.body}>Session {event.sessionId}</Text>
      ) : null}
      {ended && event.observedAtEpochMillis !== event.occurredAtEpochMillis ? (
        <Text style={styles.body}>
          {later ? 'Recorded later' : 'Recorded'}{' '}
          {new Date(event.observedAtEpochMillis).toLocaleString()}
        </Text>
      ) : null}
      {permission ? (
        <Text style={styles.body}>Exact change time unknown</Text>
      ) : null}
    </View>
  );
}

type RequestMode = 'replace' | 'more';

export default function HistoryScreen(): React.JSX.Element {
  const [page, setPage] = useState<HistoryPage | null>(null);
  const [loading, setLoading] = useState<RequestMode | null>('replace');
  const [failed, setFailed] = useState<RequestMode | null>(null);
  const nextRequest = useRef(0);
  const activeRequest = useRef<number | null>(null);

  const load = useCallback(async (before: HistoryCursor | null) => {
    if (before && activeRequest.current !== null) return;
    const id = ++nextRequest.current;
    activeRequest.current = id;
    const mode = before ? 'more' : 'replace';
    setLoading(mode);
    setFailed(null);
    try {
      const result = await history.recent(PAGE_SIZE, before);
      if (id !== activeRequest.current) return;
      setPage(previous => {
        if (!before || !previous) return result;
        const seen = new Set(previous.events.map(event => event.eventId));
        const additional = result.events.filter(event => {
          if (seen.has(event.eventId)) return false;
          seen.add(event.eventId);
          return true;
        });
        return {
          events: [...previous.events, ...additional],
          next: result.next,
        };
      });
    } catch {
      if (id === activeRequest.current) setFailed(mode);
    } finally {
      if (id === activeRequest.current) {
        activeRequest.current = null;
        setLoading(null);
      }
    }
  }, []);

  useEffect(() => {
    load(null);
    return () => {
      activeRequest.current = null;
    };
  }, [load]);

  const cursor = page?.next ?? null;
  const footer = (
    <View style={styles.controls}>
      {loading ? (
        <Text style={styles.body} accessibilityLiveRegion="polite">
          {loading === 'more'
            ? 'Loading earlier events...'
            : 'Loading history...'}
        </Text>
      ) : failed ? (
        <>
          <Text style={styles.body} accessibilityRole="alert">
            {failed === 'more'
              ? 'Could not load earlier events'
              : 'Could not load history'}
          </Text>
          <Button
            title="Retry"
            onPress={() => load(failed === 'more' ? cursor : null)}
          />
        </>
      ) : cursor ? (
        <Button title="Load earlier events" onPress={() => load(cursor)} />
      ) : page ? (
        <Text style={styles.body}>
          {page.events.length ? 'End of history' : 'No history recorded yet'}
        </Text>
      ) : null}
    </View>
  );

  return (
    <SafeAreaView style={styles.page} edges={['bottom', 'left', 'right']}>
      <FlatList
        data={page?.events ?? []}
        keyExtractor={event => event.eventId}
        renderItem={({ item }) => <EventRow event={item} />}
        contentContainerStyle={styles.content}
        ListHeaderComponent={
          <Button
            title="Refresh history"
            disabled={loading === 'replace'}
            onPress={() => load(null)}
          />
        }
        ListFooterComponent={footer}
      />
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  page: { flex: 1, backgroundColor: '#faf8f3' },
  content: { padding: 24, gap: 12 },
  controls: { gap: 8, paddingVertical: 8 },
  row: { backgroundColor: '#e5eee7', padding: 14, borderRadius: 8, gap: 4 },
  event: { color: '#19251d', fontSize: 17, fontWeight: '600' },
  body: { color: '#334338', fontSize: 15 },
});
