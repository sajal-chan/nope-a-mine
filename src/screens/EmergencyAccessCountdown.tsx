import React, { useCallback, useState } from 'react';
import { useFocusEffect } from '@react-navigation/native';
import { AppState, AppStateStatus, Text } from 'react-native';
import { blocking } from '../native/BlockingModule';

export default function EmergencyAccessCountdown(): React.JSX.Element | null {
  const [remaining, setRemaining] = useState<number | null>(null);

  useFocusEffect(
    useCallback(() => {
      let generation = 0;
      let timer: ReturnType<typeof setTimeout> | undefined;
      const stop = () => {
        generation++;
        if (timer !== undefined) clearTimeout(timer);
      };
      const refresh = async () => {
        const current = ++generation;
        try {
          const snapshot = await blocking.getRuntimeSnapshot();
          if (current !== generation) return;
          const access = snapshot.remaining.accessMillis;
          if (
            !snapshot.enforcement.available ||
            snapshot.phase !== 'OVERRIDE_ACTIVE' ||
            access <= 0
          ) {
            setRemaining(null);
            return;
          }
          setRemaining(access);
          timer = setTimeout(refresh, Math.min(1_000, access));
        } catch {
          if (current === generation) setRemaining(null);
        }
      };
      const update = (state: AppStateStatus | null) => {
        stop();
        setRemaining(null);
        if (!state || state === 'active') refresh();
      };
      const subscription = AppState.addEventListener('change', update);
      update(AppState.currentState);
      return () => {
        subscription.remove();
        stop();
      };
    }, []),
  );

  if (remaining === null) return null;
  const seconds = Math.ceil(remaining / 1_000);
  const minutes = Math.floor(seconds / 60);
  return (
    <Text>{`Emergency access remaining: ${minutes}:${String(
      seconds % 60,
    ).padStart(2, '0')}`}</Text>
  );
}
