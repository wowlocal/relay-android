package org.relaychat.agent.store;

/**
 * Small string values that outlive the process. Relay: the account's {@code RelayDatabase.kv} (deleted at logout) and
 * the app-wide SharedPreferences {@code relay_global}.
 */
public interface KeyValueStore {
    String get(String key);

    void put(String key, String value);

    void remove(String key);

    /** In memory, for tests and hosts without storage. */
    final class Memory implements KeyValueStore {
        private final java.util.HashMap<String, String> map = new java.util.HashMap<String, String>();

        @Override
        public synchronized String get(String key) {
            return map.get(key);
        }

        @Override
        public synchronized void put(String key, String value) {
            map.put(key, value);
        }

        @Override
        public synchronized void remove(String key) {
            map.remove(key);
        }
    }
}
