/* eslint-env jest */

jest.mock('react-native-safe-area-context', () => {
  return require('react-native-safe-area-context/jest/mock').default;
});

require('react-native-screens').enableScreens(false);
