package org.srx.monitor;

import android.os.FileObserver;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/** 通过 inotify 观察实际目录变化；调用方由 Provider 链路单独提供，不能在这里猜测。 */
final class MonitorObserver {
  private static final int MAX_DIRECTORIES = 8192;
  private static final long WRITE_COALESCE_MS = 1000;
  private static final String[] EXCLUDED_ROOTS = {
      "/data/media/0/Android/data", "/data/media/0/Android/obb",
      "/data/media/0/.thumbnails",
      "/data/media/0/.transforms", "/data/media/0/.trash"
  };
  private static final int MASK = FileObserver.CREATE | FileObserver.CLOSE_WRITE | FileObserver.MOVED_FROM
      | FileObserver.MOVED_TO | FileObserver.DELETE | FileObserver.MODIFY;
  private final File root;
  private final BiConsumer<String, Integer> sink;
  private final ArrayList<FileObserver> observers = new ArrayList<>();
  private final AtomicBoolean rebuildScheduled = new AtomicBoolean();
  private final ConcurrentHashMap<String, Long> lastWriteByPath = new ConcurrentHashMap<>();

  MonitorObserver(File root, BiConsumer<String, Integer> sink) {
    this.root = root;
    this.sink = sink;
  }

  synchronized void start() {
    rebuild();
  }

  synchronized void stop() {
    for (FileObserver observer : observers)
      observer.stopWatching();
    observers.clear();
  }

  private synchronized void rebuild() {
    rebuildScheduled.set(false);
    for (FileObserver observer : observers)
      observer.stopWatching();
    observers.clear();
    ArrayList<File> directories = new ArrayList<>();
    collect(root, directories);
    for (File directory : directories) {
      FileObserver observer = new FileObserver(directory, MASK) {
        @Override
        public void onEvent(int event, String name) {
          if (name == null || name.isEmpty()) return;
          File path = new File(directory, name);
          int kind = event & FileObserver.ALL_EVENTS;
          if ((kind & (FileObserver.CLOSE_WRITE | FileObserver.MODIFY)) != 0) {
            long now = System.currentTimeMillis();
            Long previous = lastWriteByPath.put(path.getAbsolutePath(), now);
            if (previous != null && now - previous < WRITE_COALESCE_MS) return;
          }
          sink.accept(path.getAbsolutePath(), kind);
          if ((event & (FileObserver.CREATE | FileObserver.MOVED_TO)) != 0 && path.isDirectory())
            scheduleRebuild();
          else if ((event & (FileObserver.DELETE | FileObserver.MOVED_FROM)) != 0)
            scheduleRebuild();
        }
      };
      observer.startWatching();
      observers.add(observer);
    }
  }

  private void scheduleRebuild() {
    if (!rebuildScheduled.compareAndSet(false, true)) return;
    new Thread(() -> {
      try { Thread.sleep(250); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
      synchronized (MonitorObserver.this) { rebuild(); }
    }, "srx-monitor-watch-refresh").start();
  }

  private static boolean excluded(File directory) {
    String path = directory.getAbsolutePath();
    for (String root : EXCLUDED_ROOTS) {
      if (path.equals(root) || path.startsWith(root + File.separator)) return true;
    }
    String name = directory.getName();
    return name.equalsIgnoreCase("cache") || name.equalsIgnoreCase("code_cache");
  }

  private static void collect(File directory, List<File> output) {
    if (output.size() >= MAX_DIRECTORIES || !directory.isDirectory() || excluded(directory)) return;
    output.add(directory);
    File[] children = directory.listFiles(File::isDirectory);
    if (children == null) return;
    for (File child : children) {
      if (output.size() >= MAX_DIRECTORIES) return;
      collect(child, output);
    }
  }
}
