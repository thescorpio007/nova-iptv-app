using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;

namespace Nova.Core
{
    /// <summary>
    /// 🗒 The 7-day record: everything Nova does and every problem it meets, written to a plain text file as it happens
    /// (handed to the file system every second), one file per day, in Downloads\NovaIPTV\Logs\Live:
    ///
    ///     nova-2026-12-02.log
    ///
    /// It can be copied at any moment (Explorer, a network share). Files older than 7 days are deleted.
    /// Lines: "16:54:33.120 PLAYED …", "HEALTH", "RECONNECT", "PROBLEM", "EXTERNAL", and "LOG …" (Nova's own detailed lines,
    /// capped per day so the record never fills the disk). Same as the Android app's 7-day record.
    /// </summary>
    public static class NovaRecord
    {
        private const int KeepDays = 7;
        private const long EventCap = 40L << 20; // bytes a day for events
        private const long DetailCap = 40L << 20; // bytes a day for the detailed lines

        private sealed class Line
        {
            public bool Detailed;
            public string Text;
        }

        private static readonly BlockingCollection<Line> Queue = new BlockingCollection<Line>(new ConcurrentQueue<Line>(), 20000);
        private static volatile bool _started;
        private static Func<string> _folderProvider;
        private static volatile string _folder;
        private static volatile string _lastError;

        private static readonly object ReconnectLock = new object();
        private static readonly List<string> ReconnectLines = new List<string>();

        public static void Init(Func<string> folderProvider)
        {
            if (_started) return;
            _started = true;
            _folderProvider = folderProvider;
            var t = new Thread(WriteLoop) { IsBackground = true, Name = "nova-record" };
            t.Start();
        }

        /// <summary>One line in the record: kind is a short capital word (PLAYED, HEALTH, PROBLEM…).</summary>
        public static void Event(string kind, string text)
        {
            if (!_started) return;
            Queue.TryAdd(new Line { Detailed = false, Text = Stamp() + " " + kind + " " + Clean(text) });
            if (kind == "PROBLEM") { var h = ProblemHook; if (h != null) { try { h(); } catch { } } }
        }

        /// <summary>Called when a PROBLEM line is written (the Nova connector uploads then).</summary>
        public static Action ProblemHook;

        /// <summary>The folder of the day files, or null when it can't be written.</summary>
        public static string Folder() { return _folder; }

        /// <summary>The lines written today at or after the given time (for a test's report).</summary>
        public static List<string> Since(DateTime from)
        {
            var res = new List<string>();
            try
            {
                var dir = _folder;
                if (dir == null) return res;
                var f = Path.Combine(dir, "nova-" + from.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture) + ".log");
                if (!File.Exists(f)) return res;
                var stamp = from.ToString("HH:mm:ss.fff", CultureInfo.InvariantCulture);
                using (var fs = new FileStream(f, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                using (var r = new StreamReader(fs, Encoding.UTF8))
                {
                    string line;
                    while ((line = r.ReadLine()) != null)
                        if (line.Length > 12 && line[2] == ':' && string.CompareOrdinal(line.Substring(0, 12), stamp) >= 0) res.Add(line);
                }
            }
            catch { }
            return res;
        }

        /// <summary>One of Nova's own detailed lines (counted in its own daily cap).</summary>
        public static void Detail(string kind, string text)
        {
            if (!_started) return;
            Queue.TryAdd(new Line { Detailed = true, Text = Stamp() + " LOG " + kind + " " + Clean(text) });
        }

        /// <summary>A live reconnect: the line is kept for the playback report (last 40) and written to the record.</summary>
        public static void Reconnect(string title, string text)
        {
            var line = DateTime.Now.ToString("dd/MM HH:mm:ss", CultureInfo.InvariantCulture) + " " + title + " " + text;
            lock (ReconnectLock)
            {
                ReconnectLines.Insert(0, line);
                if (ReconnectLines.Count > 40) ReconnectLines.RemoveRange(40, ReconnectLines.Count - 40);
            }
            Event("RECONNECT", title + " " + text);
        }

        /// <summary>The newest live reconnects, newest first.</summary>
        public static List<string> Reconnects()
        {
            lock (ReconnectLock) return ReconnectLines.ToList();
        }

        /// <summary>For the report: where the record is, or why it can't be written.</summary>
        public static string Where()
        {
            var f = _folder;
            return f != null ? f + " · 7 days, one file a day, updated every second"
                : "not written" + (_lastError != null ? " (" + _lastError + ")" : "");
        }

        private static string Stamp() { return DateTime.Now.ToString("HH:mm:ss.fff", CultureInfo.InvariantCulture); }

        private static string Clean(string s) { return (s ?? "").Replace('\r', ' ').Replace('\n', ' '); }

        // ------------------------------------------------------------------ writer

        private static string PickFolder()
        {
            try
            {
                var d = _folderProvider == null ? null : _folderProvider();
                if (string.IsNullOrEmpty(d)) return null;
                Directory.CreateDirectory(d);
                var test = Path.Combine(d, ".write-test");
                File.WriteAllText(test, "ok");
                File.Delete(test);
                return d;
            }
            catch (Exception e) { _lastError = e.Message; return null; }
        }

        private static void WriteLoop()
        {
            StreamWriter writer = null;
            var openDay = "";
            long size = 0, detailSize = 0;
            var lastClean = DateTime.MinValue;
            var lastFlush = DateTime.UtcNow;
            var batch = new List<Line>();
            while (true)
            {
                try
                {
                    Line first;
                    if (Queue.TryTake(out first, 1000)) { batch.Add(first); Line more; while (batch.Count < 5000 && Queue.TryTake(out more)) batch.Add(more); }
                    if (_folder == null) _folder = PickFolder();
                    var dir = _folder;
                    if (dir != null && batch.Count > 0)
                    {
                        var day = DateTime.Now.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
                        if (day != openDay || writer == null)
                        {
                            try { if (writer != null) writer.Dispose(); } catch { }
                            var f = new FileInfo(Path.Combine(dir, "nova-" + day + ".log"));
                            size = f.Exists ? f.Length : 0; detailSize = 0;
                            writer = new StreamWriter(new FileStream(f.FullName, FileMode.Append, FileAccess.Write, FileShare.ReadWrite | FileShare.Delete), new UTF8Encoding(false), 64 * 1024);
                            openDay = day;
                            if (size == 0) writer.Write("Nova IPTV record · " + day + " · times are this PC's time\r\n");
                        }
                        foreach (var l in batch)
                        {
                            if (l.Detailed) { if (detailSize > DetailCap) continue; }
                            else if (size - detailSize > EventCap) continue;
                            var s = l.Text + "\r\n";
                            writer.Write(s);
                            size += s.Length;
                            if (l.Detailed) detailSize += s.Length;
                        }
                        batch.Clear();
                    }
                    // Every second the lines are handed to the file system, so a copy made at any time is current.
                    var now = DateTime.UtcNow;
                    if (writer != null && (now - lastFlush).TotalMilliseconds >= 900) { writer.Flush(); lastFlush = now; }
                    if ((DateTime.Now - lastClean).TotalMinutes >= 10) { lastClean = DateTime.Now; if (dir != null) DeleteOld(dir); }
                }
                catch (Exception e)
                {
                    // Drive unplugged / folder gone: pick the folder again next time.
                    _lastError = e.Message;
                    try { if (writer != null) writer.Dispose(); } catch { }
                    writer = null; openDay = ""; _folder = null; batch.Clear();
                    Thread.Sleep(2000);
                }
            }
        }

        /// <summary>Deletes the day files older than 7 days.</summary>
        private static void DeleteOld(string dir)
        {
            try
            {
                var oldest = DateTime.Now.AddDays(-(KeepDays - 1)).ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
                foreach (var f in new DirectoryInfo(dir).GetFiles("nova-*.log"))
                {
                    var d = Path.GetFileNameWithoutExtension(f.Name).Substring(5);
                    if (string.CompareOrdinal(d, oldest) < 0) { try { f.Delete(); } catch { } }
                }
            }
            catch { }
        }
    }
}
