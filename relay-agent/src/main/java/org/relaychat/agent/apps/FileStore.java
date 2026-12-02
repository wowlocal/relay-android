package org.relaychat.agent.apps;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/**
 * Files that outlive the process, under one root, addressed by relative paths with {@code /} (docs/relay/AGENT-BROWSER.md
 * §3: the apps cache {@code relay-apps/<userId>/…}, the browsing context {@code relay-browsing/<userId>.json}). Relay:
 * {@link Dir} over {@code Context.getFilesDir()}, deleted at logout. Writes are atomic (a reader sees the old or the new
 * bytes). Implementations are thread-safe.
 */
public interface FileStore {
    /** The bytes, or null when there is no such file. */
    byte[] read(String path);

    /** Writes (replacing) the file, creating its folders; false when it failed. */
    boolean write(String path, byte[] data);

    /** Deletes a file, or a folder with everything in it; true when something was deleted. */
    boolean delete(String path);

    /** The names directly in a folder (files and folders), sorted; empty when there is none. */
    List<String> list(String dir);

    boolean exists(String path);

    /** On disk under {@code root} (temporary file + rename). */
    final class Dir implements FileStore {
        private final File root;

        public Dir(File root) {
            this.root = root;
        }

        private File file(String path) {
            if (path.startsWith("/") || path.contains("..") || path.contains("\\")) {
                throw new IllegalArgumentException("not a relative path: " + path);
            }
            return new File(root, path);
        }

        @Override
        public byte[] read(String path) {
            File f = file(path);
            if (!f.isFile()) {
                return null;
            }
            FileInputStream in = null;
            try {
                in = new FileInputStream(f);
                long length = f.length();
                if (length > Integer.MAX_VALUE) {
                    return null;
                }
                byte[] out = new byte[(int) length];
                int at = 0;
                while (at < out.length) {
                    int n = in.read(out, at, out.length - at);
                    if (n < 0) break;
                    at += n;
                }
                return at == out.length ? out : java.util.Arrays.copyOf(out, at);
            } catch (IOException e) {
                return null;
            } finally {
                close(in);
            }
        }

        @Override
        public synchronized boolean write(String path, byte[] data) {
            File f = file(path);
            File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                return false;
            }
            File tmp = new File(dir, f.getName() + ".tmp");
            FileOutputStream out = null;
            try {
                out = new FileOutputStream(tmp);
                out.write(data);
                out.getFD().sync();
            } catch (IOException e) {
                close(out);
                tmp.delete();
                return false;
            }
            close(out);
            if (!tmp.renameTo(f)) {
                tmp.delete();
                return false;
            }
            return true;
        }

        @Override
        public synchronized boolean delete(String path) {
            return deleteTree(file(path));
        }

        private static boolean deleteTree(File f) {
            if (!f.exists()) {
                return false;
            }
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteTree(c);
            }
            return f.delete();
        }

        @Override
        public List<String> list(String dir) {
            String[] names = (dir.isEmpty() ? root : file(dir)).list();
            List<String> out = new ArrayList<String>();
            if (names != null) {
                for (String n : names) {
                    if (!n.endsWith(".tmp")) out.add(n);
                }
            }
            Collections.sort(out);
            return out;
        }

        @Override
        public boolean exists(String path) {
            return file(path).exists();
        }

        private static void close(java.io.Closeable c) {
            if (c != null) {
                try {
                    c.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** In memory, for tests. */
    final class Memory implements FileStore {
        private final TreeMap<String, byte[]> files = new TreeMap<String, byte[]>();
        /** Writes fail while true (a full disk). */
        public volatile boolean failWrites;
        public int writes;

        @Override
        public synchronized byte[] read(String path) {
            byte[] b = files.get(path);
            return b != null ? b.clone() : null;
        }

        @Override
        public synchronized boolean write(String path, byte[] data) {
            if (failWrites) {
                return false;
            }
            writes++;
            files.put(path, data.clone());
            return true;
        }

        @Override
        public synchronized boolean delete(String path) {
            boolean any = files.remove(path) != null;
            String prefix = path.endsWith("/") ? path : path + "/";
            for (String k : new ArrayList<String>(files.subMap(prefix, prefix + Character.MAX_VALUE).keySet())) {
                files.remove(k);
                any = true;
            }
            return any;
        }

        @Override
        public synchronized List<String> list(String dir) {
            String prefix = dir.isEmpty() ? "" : (dir.endsWith("/") ? dir : dir + "/");
            java.util.TreeSet<String> names = new java.util.TreeSet<String>();
            for (String k : files.subMap(prefix, prefix + Character.MAX_VALUE).keySet()) {
                String rest = k.substring(prefix.length());
                int slash = rest.indexOf('/');
                names.add(slash < 0 ? rest : rest.substring(0, slash));
            }
            return new ArrayList<String>(names);
        }

        @Override
        public synchronized boolean exists(String path) {
            if (files.containsKey(path)) {
                return true;
            }
            String prefix = path + "/";
            return !files.subMap(prefix, prefix + Character.MAX_VALUE).isEmpty();
        }

        /** Every path, for tests. */
        public synchronized List<String> paths() {
            return new ArrayList<String>(files.keySet());
        }
    }
}
