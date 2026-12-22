import React, { useEffect, useState } from 'react';
import { Alert, Button, ScrollView, StyleSheet, Text } from 'react-native';
import {
  NavigationContainer,
  useNavigation,
  usePreventRemove,
} from '@react-navigation/native';
import {
  createNativeStackNavigator,
  NativeStackScreenProps,
} from '@react-navigation/native-stack';
import { SafeAreaProvider, SafeAreaView } from 'react-native-safe-area-context';
import SetupScreen from './src/screens/SetupScreen';
import DashboardScreen from './src/screens/DashboardScreen';
import HistoryScreen from './src/screens/HistoryScreen';
import ScheduleSettings from './src/screens/ScheduleSettings';
import { blocking } from './src/native/BlockingModule';

type Routes = {
  Permissions: undefined;
  Dashboard: undefined;
  History: undefined;
  Schedule: undefined;
};
const Stack = createNativeStackNavigator<Routes>();

function Permissions({
  navigation,
}: NativeStackScreenProps<Routes, 'Permissions'>): React.JSX.Element {
  return (
    <SetupScreen
      showSchedule={false}
      onContinue={() => navigation.popTo('Dashboard')}
    />
  );
}

function Dashboard({
  navigation,
}: NativeStackScreenProps<Routes, 'Dashboard'>): React.JSX.Element {
  return (
    <DashboardScreen
      openHistory={() => navigation.navigate('History')}
      openPermissions={() => navigation.navigate('Permissions')}
      openSchedule={() => navigation.navigate('Schedule')}
    />
  );
}

function ScheduleScreen(): React.JSX.Element {
  const navigation = useNavigation();
  const [dirty, setDirty] = useState(false);
  const [saving, setSaving] = useState(false);
  usePreventRemove(dirty || saving, ({ data }) => {
    if (saving) {
      Alert.alert('Saving schedule', 'Please wait for the save to finish.');
      return;
    }
    Alert.alert(
      'Discard unsaved changes?',
      'Your schedule draft has not been saved.',
      [
        { text: 'Keep editing', style: 'cancel' },
        {
          text: 'Discard',
          style: 'destructive',
          onPress: () => navigation.dispatch(data.action),
        },
      ],
    );
  });
  return (
    <SafeAreaView style={styles.page}>
      <ScrollView
        contentContainerStyle={styles.content}
        keyboardShouldPersistTaps="handled"
      >
        <ScheduleSettings onDirtyChange={setDirty} onSavingChange={setSaving} />
        <Button title="Back to dashboard" onPress={() => navigation.goBack()} />
      </ScrollView>
    </SafeAreaView>
  );
}

export default function App(): React.JSX.Element {
  const [initialRoute, setInitialRoute] = useState<
    'Permissions' | 'Dashboard' | null
  >(null);
  useEffect(() => {
    let alive = true;
    blocking.getScheduleConfiguration().then(
      snapshot => {
        if (alive)
          setInitialRoute(snapshot.policy ? 'Dashboard' : 'Permissions');
      },
      () => {
        if (alive) setInitialRoute('Permissions');
      },
    );
    return () => {
      alive = false;
    };
  }, []);
  if (!initialRoute) return <Text>Loading setup...</Text>;
  return (
    <SafeAreaProvider>
      <NavigationContainer>
        <Stack.Navigator initialRouteName={initialRoute}>
          <Stack.Screen
            name="Permissions"
            component={Permissions}
            options={{ title: 'Accessibility access' }}
          />
          <Stack.Screen name="Dashboard" component={Dashboard} />
          <Stack.Screen name="History" component={HistoryScreen} />
          <Stack.Screen
            name="Schedule"
            component={ScheduleScreen}
            options={{ title: 'Apps and schedule' }}
          />
        </Stack.Navigator>
      </NavigationContainer>
    </SafeAreaProvider>
  );
}

const styles = StyleSheet.create({
  page: { flex: 1 },
  content: { padding: 24 },
});
